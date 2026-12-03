[CmdletBinding()]
param(
    [string]$OutputDirectory,
    [switch]$RunTests
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$project = Join-Path $repo 'tools/bootstrap_validation'
$tool = Join-Path $project 'verify_bootstrap.py'
$template = Join-Path $repo 'infra/bootstrap/template.json'
if (-not (Test-Path -LiteralPath $tool -PathType Leaf) -or
    -not (Test-Path -LiteralPath $template -PathType Leaf)) {
    throw 'The bootstrap source/tool is absent. This command never deploys or configures AWS.'
}
if (-not $OutputDirectory) {
    $OutputDirectory = Join-Path $repo ('build/bootstrap-source-checks/' + [guid]::NewGuid())
}
$output = [IO.Path]::GetFullPath($OutputDirectory)
if (Test-Path -LiteralPath $output) { throw 'Use a new output directory; existing evidence is never overwritten.' }
New-Item -ItemType Directory -Path $output | Out-Null

function Invoke-LoggedNative([string[]]$Arguments, [string]$Label) {
    $ErrorActionPreference = 'Continue'
    & uv @Arguments 1> (Join-Path $output ($Label + '.stdout.log')) 2> (Join-Path $output ($Label + '.stderr.log'))
    if ($LASTEXITCODE -ne 0) { throw "$Label failed; inspect retained offline validation logs in $output" }
}

Push-Location $repo
try {
    $arguments = @('run', '--frozen', '--offline', '--project', $project, 'python')
    $resultPath = Join-Path $output 'validation.json'
    Invoke-LoggedNative ($arguments + @($tool, 'validate', '--template', $template, '--output', $resultPath)) 'validate'
    $result = Get-Content -LiteralPath $resultPath -Raw | ConvertFrom-Json
    $stdoutResult = Get-Content -LiteralPath (Join-Path $output 'validate.stdout.log') -Raw | ConvertFrom-Json
    $digest = (Get-FileHash -LiteralPath $template -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($result.scope -cne 'offline-source-validation' -or $result.deployment_authorized -ne $false -or
        $result.region -cne 'us-east-1' -or $result.template_sha256 -cne $digest -or
        $result.network_attempts -ne 0 -or
        $result.template_bytes -ne (Get-Item -LiteralPath $template).Length -or
        $result.diagnostics.errors -ne 0 -or $result.diagnostics.warnings -ne 0 -or
        $result.diagnostics.informational -ne 0 -or @($result.diagnostics.ids).Count -ne 0 -or
        $stdoutResult.template_sha256 -cne $digest -or $stdoutResult.deployment_authorized -ne $false) {
        throw 'The offline result does not match this exact source or its non-authorizing scope.'
    }
    if ($RunTests) {
        Invoke-LoggedNative ($arguments + @('-m', 'unittest', 'discover', '-s', (Join-Path $project 'tests'), '-v')) 'tests'
    }
    Write-Output 'Offline bootstrap source validation passed; deployment_authorized=false.'
    Write-Output "Template SHA-256: $digest"
    Write-Output "Receipt: $resultPath"
} finally {
    Pop-Location
}
