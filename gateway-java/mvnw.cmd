@echo off
setlocal enabledelayedexpansion
set "MAVEN_VERSION=3.9.9"
set "MAVEN_URL=https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/%MAVEN_VERSION%/apache-maven-%MAVEN_VERSION%-bin.zip"
set "WRAPPER_HOME=%USERPROFILE%\.m2\wrapper\dists\apache-maven-%MAVEN_VERSION%"
set "MVN_BIN=%WRAPPER_HOME%\apache-maven-%MAVEN_VERSION%\bin\mvn.cmd"

if not exist "%MVN_BIN%" (
    echo [mvnw] Downloading Apache Maven %MAVEN_VERSION%...
    powershell -NoProfile -ExecutionPolicy Bypass -Command "New-Item -ItemType Directory -Force -Path '%WRAPPER_HOME%' | Out-Null; $zip = '%WRAPPER_HOME%\maven.zip'; Invoke-WebRequest -Uri '%MAVEN_URL%' -OutFile $zip; Expand-Archive -Path $zip -DestinationPath '%WRAPPER_HOME%' -Force; Remove-Item $zip -Force"
    if errorlevel 1 (
        echo [mvnw] Failed to download Maven %MAVEN_VERSION%
        exit /b 1
    )
)

call "%MVN_BIN%" %*
exit /b %ERRORLEVEL%
