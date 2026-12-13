# 从仓库 VERSION 生成程序集版本，工作台标题和启动器包内版本需指向同一次构建。
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$csc = Join-Path ([Runtime.InteropServices.RuntimeEnvironment]::GetRuntimeDirectory()) 'csc.exe'
# Use Roslyn for C# 7 (throw expressions, async event handlers).
$roslyn = Get-ChildItem "${env:ProgramFiles}\Microsoft Visual Studio\2022\*\MSBuild\Current\Bin\Roslyn\csc.exe" | Select-Object -First 1
if ($roslyn) { $csc = $roslyn.FullName } else { throw 'Install Visual Studio 2022 Build Tools with .NET desktop build tools.' }
$speechRef = Join-Path ${env:ProgramFiles(x86)} 'Reference Assemblies\Microsoft\Framework\.NETFramework\v4.8\System.Speech.dll'
if (-not (Test-Path -LiteralPath $speechRef)) { throw 'Install the .NET Framework 4.8 Developer Pack for System.Speech.' }
$wv2Ver = '1.0.2903.40'
$wv2Dir = Join-Path ([IO.Path]::GetTempPath()) "ClassBoard-WebView2-$wv2Ver"
$wv2Core = Join-Path $wv2Dir 'Microsoft.Web.WebView2.Core.dll'
$wv2WinForms = Join-Path $wv2Dir 'Microsoft.Web.WebView2.WinForms.dll'
$wv2Loader64 = Join-Path $wv2Dir 'WebView2Loader.x64.dll'
$wv2Loader86 = Join-Path $wv2Dir 'WebView2Loader.x86.dll'
$wv2Setup = Join-Path $wv2Dir 'MicrosoftEdgeWebview2Setup.exe'
if (-not ((Test-Path $wv2Core) -and (Test-Path $wv2WinForms) -and (Test-Path $wv2Loader64) -and (Test-Path $wv2Loader86))) {
    New-Item -ItemType Directory -Force -Path $wv2Dir | Out-Null
    $nupkg = Join-Path $wv2Dir "webview2-$wv2Ver.nupkg"
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -UseBasicParsing -Uri "https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/$wv2Ver/microsoft.web.webview2.$wv2Ver.nupkg" -OutFile $nupkg
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($nupkg)
    try {
        $map = @{
            'lib/net462/Microsoft.Web.WebView2.Core.dll' = $wv2Core
            'lib/net462/Microsoft.Web.WebView2.WinForms.dll' = $wv2WinForms
            'runtimes/win-x64/native/WebView2Loader.dll' = $wv2Loader64
            'runtimes/win-x86/native/WebView2Loader.dll' = $wv2Loader86
        }
        foreach ($kv in $map.GetEnumerator()) {
            $entry = $zip.GetEntry($kv.Key)
            if (-not $entry) { throw "Missing WebView2 entry: $($kv.Key)" }
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $kv.Value, $true)
        }
    } finally {
        $zip.Dispose()
        Remove-Item -Force -ErrorAction SilentlyContinue $nupkg
    }
}
if (-not (Test-Path $wv2Setup) -or (Get-Item $wv2Setup).Length -lt 500000) {
    New-Item -ItemType Directory -Force -Path $wv2Dir | Out-Null
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -UseBasicParsing -Uri 'https://go.microsoft.com/fwlink/p/?LinkId=2124703' -OutFile $wv2Setup
}
$extra = @(Get-ChildItem '*.dll' | ForEach-Object { "/reference:$($_.Name)"; "/resource:$($_.Name),$($_.Name)" })
$extra += @(
    "/reference:$wv2Core", "/resource:$wv2Core,Microsoft.Web.WebView2.Core.dll",
    "/reference:$wv2WinForms", "/resource:$wv2WinForms,Microsoft.Web.WebView2.WinForms.dll",
    "/resource:$wv2Loader64,WebView2Loader.x64.dll",
    "/resource:$wv2Loader86,WebView2Loader.x86.dll",
    "/resource:$wv2Setup,MicrosoftEdgeWebview2Setup.exe"
)
$fontDir = Join-Path $PSScriptRoot '..\..\Windows-Receiver\source\fonts'
foreach ($fontName in @('ClassBoardSans-Regular.ttf','ClassBoardSans-Bold.ttf','OFL.txt')) {
    $fontFile = Join-Path $fontDir $fontName
    $extra += "/resource:$fontFile,$fontName"
}
$inputs = @(Get-ChildItem '*.cs' | ForEach-Object { $_.Name })
$verFile = Join-Path $PSScriptRoot '..\..\VERSION'
$ver = if (Test-Path $verFile) { (Get-Content $verFile -Raw).Trim() } else { '3.3.0' }
$verParts = ($ver -split '\.') + @('0', '0', '0', '0')
$verQuad = ($verParts[0..3] | ForEach-Object { if ($_ -match '^\d+$') { $_ } else { '0' } }) -join '.'
$asmInfo = Join-Path ([IO.Path]::GetTempPath()) ("ClassBoardTeacher-AssemblyInfo-{0}.cs" -f [Guid]::NewGuid().ToString('N'))
Set-Content -Path $asmInfo -Encoding UTF8 -Value @"
using System.Reflection;
[assembly: AssemblyTitle("ClassBoard Teacher")]
[assembly: AssemblyProduct("ClassBoard Teacher")]
[assembly: AssemblyVersion("$verQuad")]
[assembly: AssemblyFileVersion("$verQuad")]
[assembly: AssemblyInformationalVersion("$ver")]
"@
try {
    & $csc /nologo /target:winexe /platform:anycpu /optimize+ /win32icon:ClassBoard.ico /out:ClassBoardTeacher.exe /reference:System.Net.Http.dll /reference:System.Windows.Forms.dll /reference:System.Drawing.dll /reference:System.Security.dll "/reference:$speechRef" /reference:System.IO.Compression.dll @extra @inputs $asmInfo
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
} finally {
    Remove-Item -Force -ErrorAction SilentlyContinue $asmInfo
}
