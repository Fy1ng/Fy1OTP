#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$OutDir = "",
    [switch]$SkipWeb,
    [switch]$SkipExtension
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not $OutDir) {
    $OutDir = Join-Path $repoRoot 'dist\release'
}

# Read version directly from Go server source so all artifacts share one canonical version.
$serverGo = Get-Content (Join-Path $repoRoot 'server\internal\api\server.go') -Raw
if ($serverGo -match 'AppVersion\s*=\s*"([^"]+)"') {
    $version = $Matches[1]
} else {
    throw 'Failed to detect AppVersion from server/internal/api/server.go'
}

Write-Host "==> Building Fy1OTP v$version cross-platform headless & extension release into $OutDir"

if (Test-Path $OutDir) {
    Remove-Item -Recurse -Force $OutDir
}
New-Item -ItemType Directory -Path $OutDir | Out-Null

# 1. Build embedded Web UI once
if (-not $SkipWeb) {
    Write-Host '==> [1/3] Building shared Web management UI...'
    Push-Location (Join-Path $repoRoot 'web')
    try {
        if (Get-Command pnpm.cmd -ErrorAction SilentlyContinue) {
            & pnpm.cmd run build
        } else {
            & npm.cmd run build
        }
        if ($LASTEXITCODE -ne 0) { throw 'web build failed' }
    } finally {
        Pop-Location
    }
}

# 2. Cross-compile pure-Go headless server for Linux / macOS / Windows (amd64 + arm64)
Write-Host '==> [2/3] Cross-compiling fy1otp-server (CGO_ENABLED=0)...'
$targets = @(
    @{ GOOS = 'linux';   GOARCH = 'amd64'; Ext = '' },
    @{ GOOS = 'linux';   GOARCH = 'arm64'; Ext = '' },
    @{ GOOS = 'darwin';  GOARCH = 'amd64'; Ext = '' },
    @{ GOOS = 'darwin';  GOARCH = 'arm64'; Ext = '' },
    @{ GOOS = 'windows'; GOARCH = 'amd64'; Ext = '.exe' },
    @{ GOOS = 'windows'; GOARCH = 'arm64'; Ext = '.exe' }
)

Push-Location (Join-Path $repoRoot 'server')
try {
    $prevCgo = $env:CGO_ENABLED
    $prevGoos = $env:GOOS
    $prevGoarch = $env:GOARCH
    try {
        foreach ($t in $targets) {
            $outName = "fy1otp-server-v$version-$($t.GOOS)-$($t.GOARCH)$($t.Ext)"
            $outPath = Join-Path $OutDir $outName
            Write-Host "    -> $outName"
            $env:CGO_ENABLED = '0'
            $env:GOOS = $t.GOOS
            $env:GOARCH = $t.GOARCH
            go build -trimpath -ldflags='-s -w' -o $outPath ./cmd/fy1otp-server
            if ($LASTEXITCODE -ne 0) { throw "go build failed for $($t.GOOS)/$($t.GOARCH)" }
        }
    } finally {
        $env:CGO_ENABLED = $prevCgo
        $env:GOOS = $prevGoos
        $env:GOARCH = $prevGoarch
    }
} finally {
    Pop-Location
}

function New-PosixZipFromDirectory {
    param(
        [Parameter(Mandatory = $true)][string]$SourceDir,
        [Parameter(Mandatory = $true)][string]$DestZip
    )
    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    if (Test-Path $DestZip) {
        Remove-Item -Force $DestZip
    }
    $resolvedSrc = (Resolve-Path $SourceDir).Path.TrimEnd('\', '/')
    $zip = [System.IO.Compression.ZipFile]::Open($DestZip, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($file in Get-ChildItem -Path $resolvedSrc -Recurse -File | Sort-Object FullName) {
            $rel = $file.FullName.Substring($resolvedSrc.Length + 1).Replace('\', '/')
            [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $zip,
                $file.FullName,
                $rel,
                [System.IO.Compression.CompressionLevel]::Optimal
            ) | Out-Null
        }
    } finally {
        $zip.Dispose()
    }
}

# 3. Build & package Chromium + Firefox browser extensions
if (-not $SkipExtension) {
    Write-Host '==> [3/3] Building & zipping Chromium + Firefox extensions...'
    Push-Location (Join-Path $repoRoot 'extension')
    try {
        & npm.cmd run build
        if ($LASTEXITCODE -ne 0) { throw 'extension build failed' }
    } finally {
        Pop-Location
    }

    $chromeZip = Join-Path $OutDir "fy1otp-extension-chromium-v$version.zip"
    $firefoxZip = Join-Path $OutDir "fy1otp-extension-firefox-v$version.zip"
    New-PosixZipFromDirectory -SourceDir (Join-Path $repoRoot 'extension\dist') -DestZip $chromeZip
    New-PosixZipFromDirectory -SourceDir (Join-Path $repoRoot 'extension\dist-firefox') -DestZip $firefoxZip
}

# 4. Generate SHA256SUMS.txt
$files = Get-ChildItem -Path $OutDir -File | Sort-Object Name
$checksumLines = foreach ($f in $files) {
    $hash = (Get-FileHash -Path $f.FullName -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $($f.Name)"
}
$checksumPath = Join-Path $OutDir 'SHA256SUMS.txt'
[System.IO.File]::WriteAllLines($checksumPath, $checksumLines, [System.Text.UTF8Encoding]::new($false))

Write-Host "==> Release artifacts ready in ${OutDir}:"
Get-ChildItem -Path $OutDir -File | Format-Table Name, Length -AutoSize
