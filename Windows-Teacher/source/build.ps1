$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$csc = Join-Path ([Runtime.InteropServices.RuntimeEnvironment]::GetRuntimeDirectory()) 'csc.exe'
# Use Roslyn for C# 7 (throw expressions, async event handlers).
$roslyn = Get-ChildItem "${env:ProgramFiles}\Microsoft Visual Studio\2022\*\MSBuild\Current\Bin\Roslyn\csc.exe" | Select-Object -First 1
if ($roslyn) { $csc = $roslyn.FullName } else { throw 'Install Visual Studio 2022 Build Tools with .NET desktop build tools.' }
$extra = @(Get-ChildItem '*.dll' | ForEach-Object { "/reference:$($_.Name)"; "/resource:$($_.Name),$($_.Name)" })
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
    & $csc /nologo /target:winexe /platform:anycpu /optimize+ /win32icon:ClassBoard.ico /out:ClassBoardTeacher.exe /reference:System.Net.Http.dll /reference:System.Windows.Forms.dll /reference:System.Drawing.dll /reference:System.Security.dll /reference:System.IO.Compression.dll @extra @inputs $asmInfo
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
} finally {
    Remove-Item -Force -ErrorAction SilentlyContinue $asmInfo
}
