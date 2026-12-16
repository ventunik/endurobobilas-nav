# Rebuilds Endurobobilas Nav and copies the APK next to this project folder.
$ErrorActionPreference = 'Stop'
$env:JAVA_HOME = 'C:\Android\jdk17'
$env:Path = "C:\Android\jdk17\bin;$env:Path"
# Java needs a short temp folder for its local sockets on this PC.
$env:JAVA_TOOL_OPTIONS = '-Djdk.net.unixdomain.tmpdir=C:\Android\tmp -Djava.io.tmpdir=C:\Android\tmp'
New-Item -ItemType Directory -Force C:\Android\tmp | Out-Null
Set-Location $PSScriptRoot
& .\gradlew.bat assembleRelease
$ver = (Select-String -Path app\build.gradle.kts -Pattern 'versionName = "(.+)"').Matches[0].Groups[1].Value
Copy-Item app\build\outputs\apk\release\app-release.apk "..\EndurobobilasNav-$ver.apk" -Force
Write-Host "APK ready: ..\EndurobobilasNav-$ver.apk"
