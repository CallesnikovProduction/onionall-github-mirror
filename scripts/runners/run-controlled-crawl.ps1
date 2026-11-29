[CmdletBinding()]
param(
    [string]$JdkHome = $env:JAVA_HOME,
    [string]$Python = 'python'
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$oldRunDir = $env:ONIONALL_RUN_DIR
$oldRunRel = $env:ONIONALL_RUN_REL
$oldPullPolicy = $env:ONIONALL_PULL_POLICY
$oldRuntimeDir = $env:ONIONALL_RUNTIME_DIR
$oldRuntimeUser = $env:ONIONALL_RUNTIME_USER
$project = $env:ONIONALL_HTTP_PROJECT_NAME
if (-not $project) { $project = 'onionall-controlled-' + [guid]::NewGuid().ToString('N').Substring(0, 12) }
if ($project -cnotmatch '^(onionall-controlled-[a-f0-9]{12}|onionall-transport-[a-f0-9]{12}-controlled)$') { throw 'Invalid ONIONALL_HTTP_PROJECT_NAME' }
if ($env:ONIONALL_HTTP_CACHED_IMAGES -and $env:ONIONALL_HTTP_CACHED_IMAGES -notin @('0', '1')) { throw 'ONIONALL_HTTP_CACHED_IMAGES must be 0 or 1' }
$cachedImages = $env:ONIONALL_HTTP_CACHED_IMAGES -eq '1'
$relative = ".runtime/controlled/$project"
$runDir = Join-Path $root $relative
$composeArgs = @('compose', '-p', $project, '-f', 'compose.yaml', '-f', (Join-Path $runDir 'deployment.json'))

function Invoke-ControlledCompose {
    param([string[]]$DockerArgs, [string]$LogName)
    if ($LogName) {
        & docker @composeArgs @DockerArgs 2>&1 | Tee-Object -FilePath (Join-Path $runDir $LogName)
    } else {
        & docker @composeArgs @DockerArgs
    }
    if ($LASTEXITCODE -ne 0) { throw "Docker command failed ($LASTEXITCODE): $($DockerArgs -join ' ')" }
}

function Invoke-ControlledReady {
    param([string]$Phase)
    $probeName = "$project-probe-$Phase"
    $readyFailure = $null
    try {
        & docker network inspect "${project}_crawler" > "$runDir/network-$Phase.json"
        if ($LASTEXITCODE -ne 0) { throw 'Controlled HTTP controlled network inspection failed' }
        $ids = @(& docker @composeArgs ps -aq frontier fixture)
        if ($LASTEXITCODE -ne 0 -or $ids.Count -ne 2) { throw 'Controlled HTTP requires frontier and fixture containers' }
        & docker inspect @ids > "$runDir/services-$Phase.json"
        if ($LASTEXITCODE -ne 0) { throw 'Controlled HTTP service inspection failed' }
        foreach ($service in (Get-Content "$runDir/services-$Phase.json" -Raw | ConvertFrom-Json)) {
            $name = $service.Config.Labels.'com.docker.compose.service'
            $network = $service.NetworkSettings.Networks.PSObject.Properties["${project}_crawler"].Value
            if (-not $service.State.Running -or -not $network -or $network.Aliases -notcontains $name) {
                throw "Controlled HTTP $name is stopped or lacks its service alias on the controlled network"
            }
        }
        & $Python test/controlled/deployment.py $runDir --fixture-inspection "$runDir/services-$Phase.json"
        if ($LASTEXITCODE -ne 0) { throw 'Fixture address pinning failed' }
        # Retain this short-lived probe until inspection, even if readiness fails.
        Invoke-ControlledCompose -DockerArgs @('run', '--name', $probeName, '--no-deps', 'probe', 'ready') -LogName "ready-$Phase.log"
    } catch {
        $readyFailure = $_
        throw "Controlled HTTP readiness failed ($Phase): $($_.Exception.Message). See ready-$Phase.log, network-$Phase.json, services-$Phase.json and services.log in $runDir"
    } finally {
        $probeCleanupFailures = @()
        try {
            & docker inspect $probeName > "$runDir/probe-$Phase.json"
            if ($LASTEXITCODE -ne 0) { throw 'Probe inspection failed' }
        } catch { $probeCleanupFailures += $_.Exception.Message }
        # Removal is still attempted if inspection or its evidence write failed.
        try {
            & docker rm $probeName *> "$runDir/probe-cleanup-$Phase.log"
            if ($LASTEXITCODE -ne 0) { throw 'Probe removal failed' }
        } catch { $probeCleanupFailures += $_.Exception.Message }
        if ($probeCleanupFailures.Count -gt 0) {
            $message = "Controlled HTTP probe cleanup failed ($Phase): $($probeCleanupFailures -join '; ')"
            if ($readyFailure) { Write-Warning -WarningAction Continue "Secondary readiness cleanup failure: $message" }
            else { throw $message }
        }
    }
}

Push-Location $root
try {
    $env:ONIONALL_PULL_POLICY = if ($cachedImages) { 'never' } else { 'missing' }
    if (-not (Test-Path target/onionall-brawler.jar)) { throw 'Build the project first' }
    if (-not $JdkHome -or -not (Test-Path "$JdkHome/bin/javac.exe")) { throw 'Pass -JdkHome pointing to a JDK (25 or newer)' }
    $pythonCommand = Get-Command $Python -ErrorAction Stop
    & docker info *> $null
    if ($LASTEXITCODE -ne 0) { throw 'Docker API unavailable or denied. Run this script from normal host PowerShell.' }
    if (Test-Path -LiteralPath $runDir) { throw "Refusing to reuse Controlled HTTP evidence: $runDir" }
    New-Item -ItemType Directory -Force "$runDir/classes" | Out-Null
    $env:ONIONALL_RUN_DIR = $runDir
    $env:ONIONALL_RUNTIME_DIR = $runDir
    if (-not $env:ONIONALL_RUNTIME_USER) { $env:ONIONALL_RUNTIME_USER = '1000:1000' }
    $env:ONIONALL_RUN_REL = $relative
    & $pythonCommand.Source test/controlled/prepare.py $runDir
    if ($LASTEXITCODE -ne 0) { throw 'Topology derivation failed' }
    $javaSources = @(Get-ChildItem test/controlled -Filter '*.java' | ForEach-Object { $_.FullName })
    & "$JdkHome/bin/javac.exe" --release 25 -cp target/onionall-brawler.jar -d "$runDir/classes" @javaSources
    if ($LASTEXITCODE -ne 0) { throw 'Test probe compilation failed' }
    Copy-Item -LiteralPath target/onionall-brawler.jar -Destination "$runDir/crawler-controlled.jar"
    & "$JdkHome/bin/jar.exe" --update --file "$runDir/crawler-controlled.jar" -C "$runDir/classes" . -C test/controlled/resources .
    if ($LASTEXITCODE -ne 0) { throw 'Test-only jar assembly failed' }
    Invoke-ControlledCompose -DockerArgs @('config', '--quiet')
    & docker @composeArgs --profile tools config --format json > "$runDir/compose.json"
    if ($LASTEXITCODE -ne 0) { throw 'Could not record resolved Controlled HTTP configuration' }
    if (-not $cachedImages) { Invoke-ControlledCompose -DockerArgs @('pull', 'frontier-init', 'frontier', 'fixture') -LogName 'pull.log' }
    [ordered]@{ cached_images = $cachedImages; pull_policy = $env:ONIONALL_PULL_POLICY } |
        ConvertTo-Json | Set-Content "$runDir/image-policy.json" -Encoding utf8
    $stormImage = if ($env:ONIONALL_STORM_IMAGE) { $env:ONIONALL_STORM_IMAGE } else { "onionall-storm:3.1.0-jre25-cleanup2" }
    & docker image inspect crawlercommons/url-frontier:2.4 $stormImage python:3.12-slim > "$runDir/images.json"
    if ($LASTEXITCODE -ne 0) { throw 'Image inspection failed' }
    $verified = $false
    $primaryFailure = $null
    try {
        Invoke-ControlledCompose -DockerArgs @('up', '-d', '--wait', '--wait-timeout', '60', 'frontier', 'fixture') -LogName 'startup.log'
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'probe', 'filter-check') -LogName 'filter-check.log'
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'probe', 'delay-check') -LogName 'delay-check.log'
        Invoke-ControlledReady -Phase 'initial'
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'probe', 'snapshot', 'empty.json')
        if ((Get-Content "$runDir/empty.json" -Raw | ConvertFrom-Json).entries.Count -ne 0) { throw 'Fresh volume was not empty' }
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'probe', 'seed', 'root')
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'crawler') -LogName 'crawl-first.log'
        # Reached only after Compose run returned exit 0; no text-log lifecycle inference.
        [ordered]@{ first_exit_code = 0 } | ConvertTo-Json | Set-Content "$runDir/crawl-runtime.json" -Encoding utf8
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'probe', 'snapshot', 'crawled.json')
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'probe', 'seed', 'pending')
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'probe', 'snapshot', 'before.json')
        Invoke-ControlledCompose -DockerArgs @('stop', '--timeout', '30', 'frontier') -LogName 'frontier-stop.log'
        Invoke-ControlledCompose -DockerArgs @('logs', '--no-color', 'frontier') -LogName 'frontier-before.log'
        # Remove only the stopped container; retain the named RocksDB volume.
        Invoke-ControlledCompose -DockerArgs @('rm', '-f', 'frontier')
        Invoke-ControlledCompose -DockerArgs @('up', '-d', '--wait', '--wait-timeout', '60', 'frontier')
        Invoke-ControlledReady -Phase 'recreated'
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'probe', 'snapshot', 'after.json')
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'crawler') -LogName 'crawl-second.log'
        [ordered]@{ first_exit_code = 0; second_exit_code = 0 } |
            ConvertTo-Json | Set-Content "$runDir/crawl-runtime.json" -Encoding utf8
        Invoke-ControlledCompose -DockerArgs @('run', '--rm', '--no-deps', 'probe', 'snapshot', 'final.json')
        & $pythonCommand.Source test/controlled/verify.py $runDir 2>&1 | Tee-Object -FilePath "$runDir/verification.log"
        if ($LASTEXITCODE -ne 0) { throw "Controlled HTTP assertions failed; evidence: $runDir" }
        $verified = $true
    } catch {
        $primaryFailure = $_
        throw "Controlled HTTP failed: $($_.Exception.Message). Inspect startup.log and services.log in $runDir; volume retained."
    } finally {
        $cleanupFailures = @()
        try {
            & docker @composeArgs ps -a --format json > "$runDir/services-final.json"
            if ($LASTEXITCODE -ne 0) { throw 'Final service inspection failed' }
        } catch { $cleanupFailures += $_.Exception.Message }
        try {
            & docker @composeArgs logs --no-color *> "$runDir/services.log"
            if ($LASTEXITCODE -ne 0) { throw 'Service log collection failed' }
        } catch { $cleanupFailures += $_.Exception.Message }
        # Diagnostic failures must not prevent scoped container/network cleanup.
        try {
            & docker @composeArgs down --timeout 60 2>&1 | Tee-Object -FilePath "$runDir/cleanup.log"
            if ($LASTEXITCODE -ne 0) { throw 'Compose down failed' }
        } catch { $cleanupFailures += $_.Exception.Message }
        try {
            $remaining = @(& docker @composeArgs ps -aq)
            if ($LASTEXITCODE -ne 0 -or @($remaining | Where-Object { $_ }).Count -ne 0) {
                throw 'Container removal could not be verified'
            }
        } catch { $cleanupFailures += $_.Exception.Message }
        try {
            & docker volume ls --filter "label=com.docker.compose.project=$project" --format '{{.Name}}' > "$runDir/retained-volumes.txt"
            if ($LASTEXITCODE -ne 0) { throw 'Could not record retained volumes' }
        } catch { $cleanupFailures += $_.Exception.Message }
        try {
            & docker volume inspect "${project}_frontier-data" > "$runDir/retained-volume.json"
            if ($LASTEXITCODE -ne 0) { throw 'Persistent frontier volume retention could not be verified' }
        } catch { $cleanupFailures += $_.Exception.Message }
        if ($cleanupFailures.Count -gt 0) {
            $message = "Cleanup could not be verified: $($cleanupFailures -join '; '). Inspect $project; volume retained. Evidence: $runDir"
            if ($primaryFailure) { Write-Warning -WarningAction Continue "Secondary Controlled HTTP cleanup failure: $message" }
            else { throw $message }
        }
    }
    if ($verified) {
        [ordered]@{ assertions_passed = $true; containers_removed = $true; project = $project;
            evidence = $relative; volume_retained = "${project}_frontier-data" } |
            ConvertTo-Json | Set-Content "$runDir/result.json" -Encoding utf8
        Write-Host "Controlled HTTP assertions passed. Review evidence and warnings before runtime acceptance: $runDir"
    }
} finally {
    $env:ONIONALL_PULL_POLICY = $oldPullPolicy
    $env:ONIONALL_RUNTIME_DIR = $oldRuntimeDir
    $env:ONIONALL_RUNTIME_USER = $oldRuntimeUser
    $env:ONIONALL_RUN_DIR = $oldRunDir
    $env:ONIONALL_RUN_REL = $oldRunRel
    Pop-Location
}
