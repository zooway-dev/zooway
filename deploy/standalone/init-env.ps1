# Run in ordinary PowerShell. Credentials are written only to the adjacent .env file.
$ErrorActionPreference = 'Stop'
$path = Join-Path $PSScriptRoot '.env'
$lockPath = Join-Path $PSScriptRoot '.env.init.lock'
$keys = 'CONTROL_ACCOUNTS_DB_PASSWORD', 'CONTROL_ACCOUNTS_ADMIN_TOKEN', 'ZOOWAY_CREDENTIAL_KEY', 'CONTROL_ACCOUNTS_SERVICE_TOKEN'

function Set-PrivateFile([string] $file) {
    if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT) {
        & chmod -- 600 $file
        if ($LASTEXITCODE) { throw 'Could not restrict .env permissions.' }
        return
    }
    $owner = [Security.Principal.WindowsIdentity]::GetCurrent().User
    $acl = [Security.AccessControl.FileSecurity]::new()
    $acl.SetAccessRuleProtection($true, $false)
    $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($owner, 'FullControl', 'Allow'))
    $info = [IO.FileInfo]::new($file)
    if ($PSVersionTable.PSEdition -eq 'Core') { [IO.FileSystemAclExtensions]::SetAccessControl($info, $acl) }
    else { $info.SetAccessControl($acl) }
}

function Get-DeclaredKeys([string] $file) {
    $quote = [char]0
    foreach ($line in [IO.File]::ReadLines($file)) {
        $text = $line
        if ($quote -eq [char]0) {
            $text = $text.TrimStart()
            if ($text.StartsWith('export ') -or $text.StartsWith("export`t")) { $text = $text.Substring(6).TrimStart() }
            $split = $text.IndexOfAny([char[]]"=`t :#")
            $name = if ($split -lt 0) { $text } else { $text.Substring(0, $split) }
            if (!$name) { continue }
            $tail = $text.Substring($name.Length).TrimStart()
            if (!$tail -or $tail.StartsWith('#')) { $name; continue }
            if ($tail[0] -notin '=', ':') { continue }
            $name
            $text = $tail.Substring(1).TrimStart()
            if (!$text -or $text[0] -notin '"', "'") { continue }
            $quote = $text[0]
            $text = $text.Substring(1)
        }
        for ($i = 0; $i -lt $text.Length; $i++) {
            if ($text[$i] -eq $quote) { $quote = [char]0; break }
            if ($text[$i] -eq '\') { $i++ }
        }
    }
    if ($quote -ne [char]0) { throw 'Unterminated quoted value in .env. Correct it and retry.' }
}

foreach ($file in $path, $lockPath) {
    if ((Test-Path -LiteralPath $file) -and
        ((Get-Item -Force -LiteralPath $file).Attributes -band ([IO.FileAttributes]::ReparsePoint -bor [IO.FileAttributes]::Directory))) {
        throw 'Expected regular .env and lock files.'
    }
}
# FileShare.None serializes two installers updating this file and releases on process exit.
$lock = [IO.File]::Open($lockPath, 'OpenOrCreate', 'ReadWrite', 'None')
$temp = $null
try {
    $present = @()
    if ([IO.File]::Exists($path)) {
        Set-PrivateFile $path
        $present = @(Get-DeclaredKeys $path)
    }
    $missing = @($keys | Where-Object { $_ -cnotin $present })
    if ($missing.Count -gt 0) {
        $temp = Join-Path $PSScriptRoot ('.env.init.' + [Guid]::NewGuid().ToString('N'))
        [IO.File]::Open($temp, 'CreateNew', 'Write', 'None').Dispose()
        Set-PrivateFile $temp
        $append = [Text.StringBuilder]::new()
        if ([IO.File]::Exists($path)) {
            [IO.File]::WriteAllBytes($temp, [IO.File]::ReadAllBytes($path))
            if ((Get-Item -Force -LiteralPath $temp).Length) { [void]$append.AppendLine() }
        }
        $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
        try {
            foreach ($key in $missing) {
                $bytes = [byte[]]::new(32)
                $rng.GetBytes($bytes)
                $hex = [BitConverter]::ToString($bytes).Replace('-', '').ToLowerInvariant()
                [void]$append.AppendLine("$key=$hex")
            }
        } finally { $rng.Dispose() }
        [IO.File]::AppendAllText($temp, $append.ToString(), [Text.UTF8Encoding]::new($false))
        if ([IO.File]::Exists($path)) { [IO.File]::Replace($temp, $path, [Management.Automation.Language.NullString]::Value) }
        else { [IO.File]::Move($temp, $path) }
    }
    Write-Output ('.env ready ({0} settings added).' -f $missing.Count)
} finally {
    if ($temp -and [IO.File]::Exists($temp)) { [IO.File]::Delete($temp) }
    $lock.Dispose()
}
