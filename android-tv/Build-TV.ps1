# Build a signed APK with a persistent, per-user Windows signing identity.
param([switch]$Personal)
$ErrorActionPreference = 'Stop'
Push-Location $PSScriptRoot
try {
    if (!$env:ANDROID_HOME) {
        foreach ($sdk in @("$env:LOCALAPPDATA\Android\Sdk", "$env:ProgramFiles\Android")) {
            if (Test-Path "$sdk\platforms\android-36") { $env:ANDROID_HOME = $sdk; break }
        }
    }
    if (!$env:JAVA_HOME -and (Test-Path "$env:ProgramFiles\Android\Android Studio\jbr")) {
        $env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"
    }
    $signer = Join-Path $env:ANDROID_HOME 'build-tools\35.0.0\apksigner.bat'
    if (!(Test-Path $signer)) { throw 'Set ANDROID_HOME and install Android build tools 35.0.0.' }
    $buildArgs = @('assembleRelease')
    $name = 'Fred-TV-Smart.apk'
    if ($Personal) {
        if (!(Test-Path 'private-assets\sources.json')) { throw 'Missing private source file.' }
        $buildArgs += '-PpersonalTv=true'
        $name = 'Fred-TV-Smart-1.7-Personal.apk'
    } else {
        $buildArgs += 'testDebugUnitTest'
    }
    & .\gradlew.bat @buildArgs
    if ($LASTEXITCODE) { throw 'Gradle build failed.' }

    $keys = Join-Path $env:LOCALAPPDATA 'FredTVSmart\Signing'
    New-Item -ItemType Directory -Force -Path $keys | Out-Null
    $store = Join-Path $keys 'tv.p12'
    $password = Join-Path $keys 'password.dpapi'
    if (!(Test-Path $password)) {
        if (Test-Path $store) { throw 'Restore the signing password before updating.' }
        $bytes = New-Object byte[] 32
        $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        $secure = ConvertTo-SecureString ([Convert]::ToBase64String($bytes)) -AsPlainText -Force
        $secure | ConvertFrom-SecureString | Set-Content -LiteralPath $password
    }
    $secure = Get-Content -LiteralPath $password | ConvertTo-SecureString
    $env:FRED_TV_SIGNING = [Net.NetworkCredential]::new('', $secure).Password
    if (!(Test-Path $store)) {
        & "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -alias fredtv -keystore $store -storetype PKCS12 -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=Fred TV Smart' -storepass:env FRED_TV_SIGNING
        if ($LASTEXITCODE) { throw 'Could not create the signing key.' }
    }
    $unsigned = (Get-ChildItem 'build\outputs\apk\release\*-unsigned.apk' -File | Select-Object -First 1).FullName
    $apk = Join-Path $PSScriptRoot "build\$name"
    & $signer sign --ks $store --ks-pass env:FRED_TV_SIGNING --out $apk $unsigned
    if ($LASTEXITCODE) { throw 'APK signing failed.' }
    & $signer verify --verbose $apk
    if ($LASTEXITCODE) { throw 'APK signature verification failed.' }
    New-Item -ItemType Directory -Force -Path '..\dist' | Out-Null
    Copy-Item -LiteralPath $apk -Destination "..\dist\$name"
    Get-Item "..\dist\$name"
} finally {
    Remove-Item Env:\FRED_TV_SIGNING -ErrorAction SilentlyContinue
    Pop-Location
}
