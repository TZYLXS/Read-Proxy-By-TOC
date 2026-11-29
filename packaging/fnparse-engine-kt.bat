@echo off
setlocal
set "JRE=%~dp0..\jre"
set "APP=%~dp0lib"
if not exist "%JRE%\bin\java.exe" (
  echo [ERROR] bundled JRE missing: %JRE%
  exit /b 2
)
rem Rhino JS rules need java.base reflection opened on JDK17 (see JavaMembers)
"%JRE%\bin\java.exe" -Dfile.encoding=UTF-8 -Xss4m --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.lang.reflect=ALL-UNNAMED --add-opens=java.base/java.text=ALL-UNNAMED -cp "%APP%\*" fnparse.MainKt -data "%~dp0data" %*
