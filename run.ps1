$ErrorActionPreference = 'Stop'
# Compile the Java server, then run it from the project root for static assets.
Set-Location $PSScriptRoot

$buildDir = Join-Path $PSScriptRoot 'build'
New-Item -ItemType Directory -Force -Path $buildDir | Out-Null
javac -encoding UTF-8 -d $buildDir (Join-Path $PSScriptRoot 'HrAttendanceServer.java')
if ($LASTEXITCODE -ne 0) {
    throw 'Java compilation failed.'
}
java -cp $buildDir HrAttendanceServer
