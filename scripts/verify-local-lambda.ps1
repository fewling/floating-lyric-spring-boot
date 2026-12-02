[CmdletBinding()]
param(
    [string]$JavaHome = $env:JAVA_HOME
)

$ErrorActionPreference = 'Stop'

function Invoke-CheckedNative([string]$Executable, [string[]]$Arguments) {
    # Windows PowerShell wraps native stderr (including JVM warnings) in ErrorRecords.
    # Preserve those diagnostics, but determine native success from its exit code.
    $ErrorActionPreference = 'Continue'
    & $Executable @Arguments 2>&1 | ForEach-Object { $_.ToString() }
    if ($LASTEXITCODE -ne 0) { throw "Native command failed with exit code $LASTEXITCODE`: $Executable" }
}

$repo = Split-Path -Parent $PSScriptRoot
if (-not $JavaHome) { throw 'Set JAVA_HOME or pass -JavaHome with a JDK 25 directory.' }
$java = Join-Path $JavaHome 'bin/java.exe'
if (-not (Test-Path -LiteralPath $java)) { throw "Java executable not found: $java" }
$previousJavaHome = $env:JAVA_HOME
$previousPath = $env:PATH
Push-Location $repo
try {
    $env:JAVA_HOME = $JavaHome
    $env:PATH = (Join-Path $JavaHome 'bin') + ';' + $env:PATH
    Invoke-CheckedNative '.\gradlew.bat' @(':services:core:lambdaZip', '--console=plain')

    $artifact = Join-Path $repo 'services/core/build/distributions/core-local-lambda.zip'
    $invocation = Join-Path $repo ('services/core/build/local-lambda-smoke/' + [guid]::NewGuid())
    New-Item -ItemType Directory -Path $invocation -Force | Out-Null
    Expand-Archive -LiteralPath $artifact -DestinationPath $invocation
    $libraries = Join-Path $invocation 'lib'
    if (-not (Test-Path -LiteralPath (Join-Path $libraries 'aws-serverless-java-container-springboot4-3.0.5.jar'))) {
        throw 'The pinned Spring Boot 4 Lambda adapter is missing from the ZIP.'
    }
    if (Get-ChildItem -LiteralPath $libraries -File | Where-Object Name -Match '^(auth-|h2-)') {
        throw 'The read-only core package must not include the prototype auth/H2 runtime.'
    }
    $coreJars = @(Get-ChildItem -LiteralPath $libraries -Filter 'core-*-plain.jar')
    if ($coreJars.Count -ne 1) { throw 'Expected exactly one application JAR in the ZIP.' }
    $coreJar = $coreJars[0]
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $coreArchive = [System.IO.Compression.ZipFile]::OpenRead($coreJar.FullName)
    try {
        if ($coreArchive.Entries.FullName -contains 'keys/dev-signing-key.pem') {
            throw 'The prototype signing key must not enter the read-only artifact.'
        }
        if ($coreArchive.Entries.FullName -notcontains 'com/floating/lyrics/core/lambda/StreamLambdaHandler.class') {
            throw 'The public handler is missing from the application JAR.'
        }
    } finally {
        $coreArchive.Dispose()
    }

    $event = Join-Path $repo 'services/core/src/test/resources/events/http-api-v2-config-read.json'
    $runner = Join-Path $PSScriptRoot 'InvokePackagedHandler.java'
    $results = @()
    foreach ($profile in @('local-fixture', 'unconfigured')) {
        $responsePath = Join-Path $invocation ($profile + '-response.json')
        Invoke-CheckedNative $java @("-Dspring.profiles.active=$profile", '-cp', (Join-Path $libraries '*'), $runner, $event, $responsePath)
        $response = Get-Content -LiteralPath $responsePath -Raw | ConvertFrom-Json
        if ($response.isBase64Encoded) {
            $bodyText = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($response.body))
        } else {
            $bodyText = $response.body
        }
        $body = $bodyText | ConvertFrom-Json
        if ($profile -eq 'local-fixture') {
            if ($response.statusCode -ne 200 -or $body.revision -ne 'local-synthetic-v1' -or
                $body.schemaVersion -ne 1 -or $body.featureFlag.isAiTranslatorEnabled -ne $false -or
                $body.featureFlag.isLyricChoreographyEnabled -ne $false -or
                $body.featureFlag.aiTranslatorProviders.Count -ne 0 -or
                $body.forceUpdateConfig.forceUpdate -ne $false) {
                throw 'The actual packaged synthetic response differs from the safe read contract.'
            }
        } elseif ($response.statusCode -ne 503 -or $body.code -ne 'POLICY_UNAVAILABLE' -or
            $body.message -ne 'Runtime configuration is unavailable.' -or $body.PSObject.Properties['revision']) {
            throw 'An unconfigured packaged invocation must fail closed without serving the fixture.'
        }
        $results += [ordered]@{ profile = $profile; statusCode = $response.statusCode; body = $body }
    }
    $receipt = [ordered]@{
        scope = 'Local unpacked Lambda ZIP only; no AWS invocation or cost/latency measurement'
        javaHome = $JavaHome
        artifact = $artifact
        sha256 = (Get-FileHash -LiteralPath $artifact -Algorithm SHA256).Hash
        handler = 'com.floating.lyrics.core.lambda.StreamLambdaHandler::handleRequest'
        adapter = 'aws-serverless-java-container-springboot4:3.0.5'
        results = $results
    }
    $receiptPath = Join-Path $repo 'services/core/build/local-lambda-smoke/receipt.json'
    $receipt | ConvertTo-Json -Depth 10 | Set-Content -LiteralPath $receiptPath -Encoding UTF8
    Get-Content -LiteralPath $receiptPath -Raw
} finally {
    Pop-Location
    $env:JAVA_HOME = $previousJavaHome
    $env:PATH = $previousPath
}
