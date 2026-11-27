param([string[]]$Tasks = @('assembleDebug', 'testDebugUnitTest', 'lintDebug'))
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
$javaDirectory = Get-ChildItem (Join-Path $projectRoot '.tools/java') -Directory | Select-Object -First 1
if (-not $javaDirectory) { throw 'JDK 17 is missing. Install a JDK in .tools/java or build with Android Studio.' }
$env:JAVA_HOME = $javaDirectory.FullName
$env:ANDROID_HOME = Join-Path $projectRoot '.tools/android-sdk'
$env:GRADLE_USER_HOME = Join-Path $projectRoot '.tools/gradle-home'
$gradle = Join-Path $projectRoot '.tools/gradle/gradle-8.13/bin/gradle.bat'
& $gradle -p $projectRoot --console=plain @Tasks
exit $LASTEXITCODE
