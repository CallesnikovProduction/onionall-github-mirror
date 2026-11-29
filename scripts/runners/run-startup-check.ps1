[CmdletBinding()]
param([string]$Python = 'python')
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
& $Python -B (Join-Path $root 'test/controlled/startup.py')
exit $LASTEXITCODE
