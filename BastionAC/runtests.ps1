# Runs the unit tests via the JUnit ConsoleLauncher, bypassing the Gradle
# test worker (which mangles non-ASCII project paths on Windows).
$proj = $PSScriptRoot

& "$proj\gradlew.bat" -p "$proj" dumpTestClasspath --console=plain --offline
if ($LASTEXITCODE -ne 0) { exit 1 }

$cp = Get-Content "$proj\build\test-classpath.txt" -Raw -Encoding UTF8
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }

# Select the whole package tree rather than listing classes: a new test file
# used to be silently skipped until someone remembered to add it here.
Push-Location $proj
try {
    # Pass long classpaths through a Java argument file on Windows.
    $argsFile = Join-Path $proj 'build\junit-classpath.args'
    [IO.File]::WriteAllText($argsFile, '-cp "' + $cp.Trim().Replace('\', '/') + '"', [Text.UTF8Encoding]::new($false))
    & $java "@$argsFile" org.junit.platform.console.ConsoleLauncher execute `
        -p dev.bastionac `
        --fail-if-no-tests --details=tree --details-theme=ascii
    $rc = $LASTEXITCODE
} finally {
    Pop-Location
}
exit $rc
