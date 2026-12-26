param([string]$Cache = "$PSScriptRoot/.deps", [switch]$Vulkan)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$assets = 'app/src/companion/assets'
$third = 'app/src/main/cpp/third_party'
foreach($dir in @($Cache, 'app/libs', "$assets/speech", $third)) {
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
}
$Cache = (Resolve-Path $Cache).Path
function Get-AronaDependency($filename, $url, $hash) {
    $target = Join-Path $Cache $filename
    if (!(Test-Path -LiteralPath $target)) {
        curl.exe --fail --location --retry 3 --output "$target.part" $url
        if ($LASTEXITCODE) {throw "Download failed: $filename"}
        if ((Get-FileHash "$target.part").Hash -ne $hash) {throw "Unexpected content: $filename"}
        Move-Item -LiteralPath "$target.part" -Destination $target
    }
    if ((Get-FileHash $target).Hash -ne $hash) {throw "Checksum mismatch: $filename"}
}
function Expand-AronaDependency($filename) {
    tar.exe -xf "$Cache/$filename" -C $Cache
    if ($LASTEXITCODE) {throw "Cannot extract $filename"}
}
$releases = 'https://github.com/k2-fsa/sherpa-onnx/releases/download'
Get-AronaDependency 'llama-check.tgz' 'https://codeload.github.com/ggml-org/llama.cpp/tar.gz/refs/tags/b6214' 'A52836F66E6A64EEAAA1F6694E44CC469C0927BEF628192A767A1C241BE511F4'
Copy-Item "$Cache/llama-check.tgz" "$third/llama-b6214.tar.gz" -Force
Get-AronaDependency 'sherpa.aar' "$releases/v1.12.20/sherpa-onnx-1.12.20.aar" 'E3905B1258B577D8D374DB798618602CEAAFF5805CBF9B356AB25267CD98144D'
Copy-Item "$Cache/sherpa.aar" 'app/libs/sherpa.aar' -Force
$asr = 'sherpa-onnx-whisper-tiny'
Get-AronaDependency "$asr.tar.bz2" "$releases/asr-models/$asr.tar.bz2" 'C46116994E539AA165266D96B325252728429C12535EB9D8B6A2B10F129E66B1'
Expand-AronaDependency "$asr.tar.bz2"
foreach($name in @('tiny-decoder.int8.onnx','tiny-encoder.int8.onnx','tiny-tokens.txt')) {
    Copy-Item "$Cache/$asr/$name" "$assets/speech" -Force
}
$tts = 'vits-piper-ru_RU-irina-medium'
Get-AronaDependency "$tts.tar.bz2" "$releases/tts-models/$tts.tar.bz2" '1FC0F54E5E084FE287C07909F2F6E0BA6D857864CF800E3AB80286A4E8233008'
Expand-AronaDependency "$tts.tar.bz2"
Add-Type -AssemblyName System.IO.Compression.FileSystem
$voice = Join-Path $PSScriptRoot "$assets/piper.zip"
if (Test-Path -LiteralPath $voice) { Remove-Item -LiteralPath $voice }
$zip = [IO.Compression.ZipFile]::Open($voice, 'Create')
try {
    $root = (Resolve-Path "$Cache/$tts").Path
    Get-ChildItem -LiteralPath $root -File -Recurse | ForEach-Object {
        $entry = $_.FullName.Substring($root.Length+1).Replace('\','/')
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, $entry) | Out-Null
    }
} finally { $zip.Dispose() }
if ($Vulkan) {
    Get-AronaDependency 'vk.tar.gz' 'https://codeload.github.com/KhronosGroup/Vulkan-Headers/tar.gz/refs/tags/v1.4.321' '7C1874F9186D9E7D5245E279CDCCAA77A66ED8F52871B428630AEB771DC7623C'
    Expand-AronaDependency 'vk.tar.gz'
    $env:VULKAN_HEADERS = "$Cache/Vulkan-Headers-1.4.321/include"
    Get-AronaDependency 'mingw.zip' 'https://github.com/mstorsjo/llvm-mingw/releases/download/20250613/llvm-mingw-20250613-ucrt-x86_64.zip' '45145C035D9246E1DE16F1873AA9AFA863D93909F4A8F363E2EB38A04031D3C3'
    $env:ARONA_MINGW = "$Cache/llvm-mingw-20250613-ucrt-x86_64"
    if (!(Test-Path "$env:ARONA_MINGW/bin/clang++.exe")) { Expand-AronaDependency 'mingw.zip' }
    $env:Path = "$env:ANDROID_HOME/cmake/3.22.1/bin;$env:ARONA_MINGW/bin;$env:Path"
}
