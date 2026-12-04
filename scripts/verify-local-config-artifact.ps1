[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$ContractRepository,
    [Parameter(Mandatory = $true)][string]$ConfigCommit,
    [Parameter(Mandatory = $true)][string]$SchemaCommit,
    [string]$ConfigRepository = (Split-Path -Parent $PSScriptRoot),
    [string]$ConfigPath = 'services/core/src/main/resources/local/runtime-config.json',
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$OutputDirectory,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
if (-not $JavaHome) { throw 'Set JAVA_HOME or pass -JavaHome with JDK 25.' }
$java = Join-Path $JavaHome 'bin/java.exe'
if (-not (Test-Path -LiteralPath $java -PathType Leaf)) { throw 'The selected Java executable is absent.' }
$toolProject = Join-Path $ContractRepository 'tools/config_artifact'
$tool = Join-Path $toolProject 'config_artifact.py'
if (-not (Test-Path -LiteralPath $tool -PathType Leaf)) { throw 'The source-owned artifact tool is absent.' }
if (-not $OutputDirectory) {
    $OutputDirectory = Join-Path $repo ('services/core/build/local-config-artifact-smoke/' + [guid]::NewGuid())
}
$output = [IO.Path]::GetFullPath($OutputDirectory)
if (Test-Path -LiteralPath $output) { throw 'Use a new output directory so verification evidence is not overwritten.' }
New-Item -ItemType Directory -Path $output | Out-Null

function Invoke-LoggedNative([string]$Executable, [string[]]$Arguments, [string]$Label) {
    # Determine native success by exit code; preserve both streams on Windows PS.
    $ErrorActionPreference = 'Continue'
    & $Executable @Arguments 1> (Join-Path $output ($Label + '.stdout.log')) 2> (Join-Path $output ($Label + '.stderr.log'))
    $code = $LASTEXITCODE
    if ($code -ne 0) { throw "$Label failed with exit code $code; inspect the retained logs in $output" }
}

$priorJavaHome = $env:JAVA_HOME
$priorPath = $env:PATH
Push-Location $repo
try {
    $env:JAVA_HOME = $JavaHome
    $env:PATH = (Join-Path $JavaHome 'bin') + ';' + $env:PATH
    $uvArguments = @('run', '--frozen')
    if ($Offline) { $uvArguments += '--offline' }
    $uvArguments += @('--project', $toolProject, 'python', $tool)
    Invoke-LoggedNative 'uv' ($uvArguments + @('build', '--config-repo', $ConfigRepository,
        '--config-commit', $ConfigCommit, '--config-path', $ConfigPath,
        '--schema-repo', $ContractRepository, '--schema-commit', $SchemaCommit,
        '--output-dir', (Join-Path $output 'immutable'))) 'build-artifact'
    $built = Get-Content -LiteralPath (Join-Path $output 'build-artifact.stdout.log') -Raw | ConvertFrom-Json
    Invoke-LoggedNative 'uv' ($uvArguments + @('verify', '--artifact', [string]$built.artifact,
        '--expected-sha256', [string]$built.sha256, '--expected-schema-sha256', [string]$built.schemaSha256,
        '--config-repo', $ConfigRepository, '--schema-repo', $ContractRepository)) 'verify-artifact'
    $verified = Get-Content -LiteralPath (Join-Path $output 'verify-artifact.stdout.log') -Raw | ConvertFrom-Json
    if ($verified.sha256 -cne $built.sha256 -or $verified.schemaSha256 -cne $built.schemaSha256) {
        throw 'Independent verification did not confirm the expected digests.'
    }

    $buildArguments = @(':services:core:lambdaZip', '--console=plain', '--no-daemon')
    if ($Offline) { $buildArguments += '--offline' }
    Invoke-LoggedNative '.\gradlew.bat' $buildArguments 'lambda-zip'
    $zip = Join-Path $repo 'services/core/build/distributions/core-local-lambda.zip'
    $extracted = Join-Path $output 'extracted'
    Expand-Archive -LiteralPath $zip -DestinationPath $extracted
    $libraries = Join-Path $extracted 'lib'
    $event = Join-Path $repo 'services/core/src/test/resources/events/http-api-v2-config-read.json'
    $servingCopy = Join-Path $output 'serving-copy.json'
    $recoveryReceipt = Join-Path $output 'packaged-recovery.json'
    Invoke-LoggedNative $java @('-Dspring.profiles.active=local-fixture',
        "-Dlocal.runtime-config-artifact=$servingCopy", "-Dlocal.runtime-config-artifact-sha256=$($built.sha256)",
        "-Dlocal.runtime-config-schema-sha256=$($built.schemaSha256)",
        '-cp', (Join-Path $libraries '*'), (Join-Path $PSScriptRoot 'InvokeArtifactRecovery.java'),
        $event, $servingCopy, [string]$built.artifact, $recoveryReceipt) 'packaged-recovery'
    $recovery = Get-Content -LiteralPath $recoveryReceipt -Raw | ConvertFrom-Json
    if (@($recovery.results).Count -ne 5) { throw 'Expected five packaged recovery reads.' }
    if (Get-Process -Id $recovery.pid -ErrorAction SilentlyContinue) {
        throw 'The packaged recovery helper process did not exit.'
    }
    $artifactHash = (Get-FileHash -LiteralPath $built.artifact -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($artifactHash -cne $built.sha256 -or
        (Get-FileHash -LiteralPath $servingCopy -Algorithm SHA256).Hash.ToLowerInvariant() -cne $built.sha256) {
        throw 'Immutable input or repaired serving copy differs from the expected bytes.'
    }
    $runtimeJars = @(Get-ChildItem -LiteralPath $libraries -File | Sort-Object Name | ForEach-Object {
        [ordered]@{ name = $_.Name; bytes = $_.Length; sha256 = (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant() }
    })
    $receipt = [ordered]@{
        scope = 'Offline Git/schema artifact build and local extracted Lambda runtime only; no AWS, active pointer, or production release'
        configurationArtifact = $built
        verifiedArtifact = $verified
        lambdaZip = $zip
        lambdaZipSha256 = (Get-FileHash -LiteralPath $zip -Algorithm SHA256).Hash.ToLowerInvariant()
        runtimeJars = $runtimeJars
        recovery = $recovery
        helperProcessAbsent = $true
        servingCopyRestored = $true
    }
    $receipt | ConvertTo-Json -Depth 30 | Set-Content -LiteralPath (Join-Path $output 'receipt.json') -Encoding UTF8
    Write-Output "Artifact verification passed: five reads 200/304/503/503/304 in one local packaged process."
    Write-Output "Receipt: $(Join-Path $output 'receipt.json')"
} finally {
    Pop-Location
    $env:JAVA_HOME = $priorJavaHome
    $env:PATH = $priorPath
}
