$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
  & python scripts/smoke.py @args
  exit $LASTEXITCODE
} finally {
  Pop-Location
}
