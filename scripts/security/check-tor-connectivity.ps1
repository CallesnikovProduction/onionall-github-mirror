[CmdletBinding()]
param([string]$Python = 'python', [int]$Seconds = 180)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
& $Python (Join-Path $root 'test/transport/tor_preflight.py') (Join-Path $root '.runtime/transport/connectivity-preflight') --seconds $Seconds
exit $LASTEXITCODE
