$ErrorActionPreference = 'Stop'
Push-Location (Join-Path $PSScriptRoot '..')
try {
  $reports = 'test-reports/host'
  New-Item -ItemType Directory -Force $reports | Out-Null
  & .\mvnw.cmd -B clean verify @args 2>&1 | Tee-Object -FilePath "$reports/verify.log"
  $result = $LASTEXITCODE
  foreach ($path in 'target/surefire-reports', 'target/failsafe-reports', 'target/site/jacoco') {
    if (Test-Path $path) {
      $destination = Join-Path $reports (Split-Path -Leaf $path)
      New-Item -ItemType Directory -Force $destination | Out-Null
      Copy-Item -Path "$path/*" -Destination $destination -Recurse -Force
    }
  }
  exit $result
} finally {
  Pop-Location
}
