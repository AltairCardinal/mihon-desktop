param(
    [Parameter(Mandatory = $true)][string]$DistPath,
    [string]$JdkHome = "",
    [string]$ClassList = "",
    [switch]$Verify
)

# Creates the class-data-sharing archive of the packaged desktop application.
#
# The archive holds the classes the start up loads, so the JVM does not have to parse
# and verify them. It is created from the class list of the start up warm up, so the
# build can produce it without starting the application.
#
# The archive is bound to the module image and to the virtual machine of the runtime,
# so it has to be produced by a launcher that lives inside the runtime image, and it
# has to be produced from the very class path the application starts with. The archive
# is placed where the virtual machine looks for its default archive, so the launcher
# needs no extra option.

$ErrorActionPreference = "Continue"

$runtime = Join-Path $DistPath "runtime"
$appDir = Join-Path $DistPath "app"
$cfg = Join-Path $appDir "Mihon Desktop.cfg"
if (-not (Test-Path $cfg)) { Write-Host "Missing launcher configuration: $cfg"; exit 1 }
if (-not (Test-Path $runtime)) { Write-Host "Missing runtime image: $runtime"; exit 1 }

if (-not $ClassList) {
    $ClassList = Join-Path $PSScriptRoot "..\app-desktop\src\main\resources\desktop-startup-warmup.txt"
}
if (-not (Test-Path $ClassList)) { Write-Host "Missing class list: $ClassList"; exit 1 }

if (-not $JdkHome) { $JdkHome = $env:JAVA_HOME }
if (-not $JdkHome) { $JdkHome = Split-Path (Split-Path (Get-Command java -ErrorAction SilentlyContinue).Source) -Parent }
$sourceLauncher = if ($JdkHome) { Join-Path $JdkHome "bin\java.exe" } else { $null }
if (-not $sourceLauncher -or -not (Test-Path $sourceLauncher)) {
    Write-Host "No JDK launcher found; the class-data-sharing archive is skipped."
    exit 0
}

$classpath = New-Object System.Collections.Generic.List[string]
foreach ($line in [System.IO.File]::ReadAllLines($cfg)) {
    if ($line.StartsWith("app.classpath=")) {
        $classpath.Add($line.Substring("app.classpath=".Length).Replace('$APPDIR', $appDir))
    }
}
if ($classpath.Count -eq 0) { Write-Host "The launcher configuration carries no class path."; exit 1 }

$serverDir = Join-Path $runtime "bin\server"
$archive = Join-Path $serverDir "classes.jsa"
if (-not (Test-Path $serverDir)) { New-Item -ItemType Directory -Force -Path $serverDir | Out-Null }
if (Test-Path $archive) {
    $existing = Get-Item $archive
    if ($existing.IsReadOnly) { $existing.IsReadOnly = $false }
    [System.IO.File]::Delete($archive)
}

$runtimeLauncher = Join-Path $runtime "bin\java.exe"
$launcherWasCopied = -not (Test-Path $runtimeLauncher)
if ($launcherWasCopied) { Copy-Item $sourceLauncher $runtimeLauncher -Force }

function Quote-JavaArgument([string]$Argument) {
    return '"' + $Argument.Replace('\', '\\').Replace('"', '\"') + '"'
}

# Java expands @files after Windows starts the process, so the classpath can exceed
# the Windows command-line limit without changing the launcher configuration.
$argumentFile = Join-Path ([IO.Path]::GetTempPath()) "mihon-cds-$([Guid]::NewGuid().ToString('N')).args"
# Match the Windows launcher code page used for native file names, without a BOM.
if ($PSVersionTable.PSEdition -eq "Core") {
    [Text.Encoding]::RegisterProvider([Text.CodePagesEncodingProvider]::Instance)
}
$argumentEncoding = [Text.Encoding]::GetEncoding(0, [Text.EncoderFallback]::ExceptionFallback, [Text.DecoderFallback]::ExceptionFallback)
$archiveArgument = Quote-JavaArgument "-XX:SharedArchiveFile=$archive"
$classpathArguments = @("-cp", (Quote-JavaArgument ($classpath -join ';')))
$archiveReady = $false

try {
    Write-Host "Creating the class-data-sharing archive of the application..."
    $dumpArguments = @($archiveArgument, "-Xshare:dump", (Quote-JavaArgument "-XX:SharedClassListFile=$ClassList")) + $classpathArguments
    [IO.File]::WriteAllBytes($argumentFile, $argumentEncoding.GetBytes(($dumpArguments -join "`n") + "`n"))
    $dumpOutput = & $runtimeLauncher "@$argumentFile" 2>&1
    $dumpExitCode = $LASTEXITCODE
    $dumpOutput |
        Where-Object { $_ -notmatch 'openjdk version|OpenJDK 64-Bit|Preload Warning|ClassNotFoundException' } |
        Select-Object -First 10 | ForEach-Object { Write-Host "  $_" }

    if ($dumpExitCode -ne 0 -or -not (Test-Path $archive)) {
        Write-Host "The archive was not produced; the application starts without it."
        exit 1
    }

    if ($Verify) {
        # HotSpot checks the application classpath when it opens the archive.
        $verifyArguments = @($archiveArgument, "-Xshare:on", "-Xlog:cds") + $classpathArguments + "-version"
        [IO.File]::WriteAllBytes($argumentFile, $argumentEncoding.GetBytes(($verifyArguments -join "`n") + "`n"))
        $check = & $runtimeLauncher "@$argumentFile" 2>&1 | Out-String
        if ($LASTEXITCODE -ne 0 -or $check -notmatch "Opened archive") {
            Write-Host "The runtime does not accept the archive; it is removed again."
            Write-Host $check
            exit 1
        }
    }

    $archiveReady = $true
    Write-Host ("Class-data-sharing archive: {0} ({1} MB)" -f $archive, [math]::Round((Get-Item $archive).Length / 1MB, 2))
} catch {
    Write-Host "The archive could not be created: $($_.Exception.Message)"
    exit 1
} finally {
    if (-not $archiveReady) { [IO.File]::Delete($archive) }
    [IO.File]::Delete($argumentFile)
    if ($launcherWasCopied) { [IO.File]::Delete($runtimeLauncher) }
}
