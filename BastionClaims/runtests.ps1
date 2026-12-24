# Runs the unit tests via the JUnit ConsoleLauncher, bypassing the Gradle
# test worker (which mangles non-ASCII project paths on Windows).
$proj = $PSScriptRoot

& "$proj\gradlew.bat" -p "$proj" dumpTestClasspath --console=plain --offline
if ($LASTEXITCODE -ne 0) { exit 1 }

$cp = Get-Content "$proj\build\test-classpath.txt" -Raw -Encoding UTF8
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }

# Select the whole package tree rather than listing classes: a new test file
# used to be silently skipped until someone remembered to add it here.
& $java -cp $cp org.junit.platform.console.ConsoleLauncher execute `
    -p dev.bastionclaims `
    --fail-if-no-tests --details=tree --details-theme=ascii
exit $LASTEXITCODE
