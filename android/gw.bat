@echo off
setlocal
set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
set "JAVA_TOOL_OPTIONS=-Djdk.net.unixdomain.tmpdir=C:\Windows\Temp"
pushd "%~dp0" || exit /b 1
call gradlew.bat --console=plain %*
set "KT_BUILD_EXIT=%ERRORLEVEL%"
popd
echo KT_BUILD_EXIT=%KT_BUILD_EXIT%
exit /b %KT_BUILD_EXIT%
