[CmdletBinding()]
param(
    [string]$JavaHome = $env:JAVA_HOME,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'

function Invoke-CheckedNative([string]$Executable, [string[]]$Arguments) {
    # Windows PowerShell wraps native stderr (including JVM warnings) in ErrorRecords.
    # Preserve those diagnostics, but determine native success from its exit code.
    $ErrorActionPreference = 'Continue'
    & $Executable @Arguments 2>&1 | ForEach-Object { $_.ToString() }
    if ($LASTEXITCODE -ne 0) { throw "Native command failed with exit code $LASTEXITCODE`: $Executable" }
}

function Get-ResponseBody($Response) {
    if ($Response.isBase64Encoded -and $Response.body) {
        return [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($Response.body))
    }
    return [string]$Response.body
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
    $buildArguments = @(':services:core:lambdaZip', '--console=plain', '--no-daemon')
    if ($Offline) { $buildArguments += '--offline' }
    Invoke-CheckedNative '.\gradlew.bat' $buildArguments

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
        $bodyText = Get-ResponseBody $response
        $body = $bodyText | ConvertFrom-Json
        if ($profile -eq 'local-fixture') {
            if ($response.statusCode -ne 200 -or $body.revision -ne 'local-synthetic-v1' -or
                $body.schemaVersion -ne 1 -or $body.featureFlag.isAiTranslatorEnabled -ne $false -or
                $body.featureFlag.isLyricChoreographyEnabled -ne $false -or
                $body.featureFlag.aiTranslatorProviders.Count -ne 0 -or
                $body.forceUpdateConfig.forceUpdate -ne $false -or $body.PSObject.Properties['pollAfterSeconds']) {
                throw 'The actual packaged synthetic response differs from the safe read contract.'
            }
            $validator = [string]$response.headers.ETag
            if ($validator -cnotmatch '^"[0-9a-f]{64}"$' -or $response.headers.'Cache-Control' -ne 'no-cache' -or
                $response.headers.'Configuration-Refresh-After' -ne '300') {
                throw 'The actual packaged response must expose the policy validator, no-cache, and default polling cadence.'
            }
        } elseif ($response.statusCode -ne 503 -or $body.code -ne 'POLICY_UNAVAILABLE' -or
            $body.message -ne 'Runtime configuration is unavailable.' -or $body.PSObject.Properties['revision'] -or
            $response.headers.PSObject.Properties['ETag'] -or $response.headers.PSObject.Properties['Configuration-Refresh-After']) {
            throw 'An unconfigured packaged invocation must fail closed without serving the fixture.'
        }
        $results += [ordered]@{
            profile = $profile
            requestIfNoneMatch = $null
            statusCode = $response.statusCode
            etag = $response.headers.ETag
            cacheControl = $response.headers.'Cache-Control'
            configurationRefreshAfter = $response.headers.'Configuration-Refresh-After'
            body = $body
        }
        if ($profile -eq 'local-fixture') {
            $conditionalEvent = Get-Content -LiteralPath $event -Raw | ConvertFrom-Json
            $conditionalEvent.headers | Add-Member -NotePropertyName 'if-none-match' -NotePropertyValue "W/$validator" -Force
            $conditionalEventPath = Join-Path $invocation 'conditional-event.json'
            $conditionalEvent | ConvertTo-Json -Depth 20 | Set-Content -LiteralPath $conditionalEventPath -Encoding UTF8
            $conditionalResponsePath = Join-Path $invocation 'conditional-response.json'
            Invoke-CheckedNative $java @("-Dspring.profiles.active=$profile", '-cp', (Join-Path $libraries '*'), $runner, $conditionalEventPath, $conditionalResponsePath)
            $conditional = Get-Content -LiteralPath $conditionalResponsePath -Raw | ConvertFrom-Json
            $conditionalBody = Get-ResponseBody $conditional
            if ($conditional.statusCode -ne 304 -or $conditionalBody.Length -ne 0 -or
                $conditional.headers.ETag -cne $validator -or $conditional.headers.'Cache-Control' -ne 'no-cache' -or
                $conditional.headers.'Configuration-Refresh-After' -ne '300') {
                throw 'A matching packaged conditional request must return 304, no body, and matching cache headers.'
            }
            $results += [ordered]@{
                profile = $profile
                requestIfNoneMatch = "W/$validator"
                statusCode = $conditional.statusCode
                etag = $conditional.headers.ETag
                cacheControl = $conditional.headers.'Cache-Control'
                configurationRefreshAfter = $conditional.headers.'Configuration-Refresh-After'
                body = $conditionalBody
            }
            # Only this invocation's new private synthetic file is edited. The
            # bundled fixture and any existing native/app fixture stay untouched.
            $fixturePath = Join-Path $invocation 'polling-fixture.json'
            $fixtureText = Get-Content -LiteralPath (Join-Path $repo 'services/core/src/main/resources/local/runtime-config.json') -Raw
            foreach ($control in @('60', 'null')) {
                ($fixtureText -replace '\A\s*\{', ('{"pollAfterSeconds":' + $control + ',')) |
                    Set-Content -LiteralPath $fixturePath -Encoding UTF8
                $pollingResponsePath = Join-Path $invocation ('polling-' + $control + '-response.json')
                Invoke-CheckedNative $java @("-Dspring.profiles.active=$profile", "-Dlocal.runtime-config-file=$fixturePath",
                    '-cp', (Join-Path $libraries '*'), $runner, $conditionalEventPath, $pollingResponsePath)
                $polling = Get-Content -LiteralPath $pollingResponsePath -Raw | ConvertFrom-Json
                $pollingBody = Get-ResponseBody $polling
                if ($control -eq '60') {
                    if ($polling.statusCode -ne 304 -or $pollingBody.Length -ne 0 -or
                        $polling.headers.ETag -cne $validator -or $polling.headers.'Cache-Control' -ne 'no-cache' -or
                        $polling.headers.'Configuration-Refresh-After' -ne '60') {
                        throw 'Packaged storage-only cadence must change the header without changing the policy validator.'
                    }
                } else {
                    $errorBody = $pollingBody | ConvertFrom-Json
                    if ($polling.statusCode -ne 503 -or $errorBody.code -ne 'POLICY_UNAVAILABLE' -or
                        $errorBody.message -ne 'Runtime configuration is unavailable.' -or
                        $polling.headers.PSObject.Properties['ETag'] -or
                        $polling.headers.PSObject.Properties['Configuration-Refresh-After']) {
                        throw 'Invalid packaged delivery metadata must fail closed before conditional response handling.'
                    }
                }
                $results += [ordered]@{
                    profile = $profile
                    storagePollAfterSeconds = $control
                    requestIfNoneMatch = "W/$validator"
                    statusCode = $polling.statusCode
                    etag = $polling.headers.ETag
                    cacheControl = $polling.headers.'Cache-Control'
                    configurationRefreshAfter = $polling.headers.'Configuration-Refresh-After'
                    body = $pollingBody
                }
            }
        }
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
