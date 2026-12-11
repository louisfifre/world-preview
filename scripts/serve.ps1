param(
    [string]$Pack,
    [string]$Dir,
    [string]$Out,
    [string]$Exports,
    [int]$Port = 25590,
    [switch]$NoWindow,
    [int]$ParentPid
)

$ErrorActionPreference = 'Stop'
$RepoRoot = Split-Path $PSScriptRoot -Parent
$DefaultDir = Join-Path $RepoRoot 'run\preview'

function Resolve-Pack([string]$Pack) {
    if (-not $Pack) { $Pack = $env:WORLD_PREVIEW_PACK }
    if (-not $Pack) { throw 'No pack given. Pass -Pack <a game folder or a packwiz pack>, or set WORLD_PREVIEW_PACK.' }
    if (-not (Test-Path $Pack -PathType Container)) { throw "No such folder: $Pack" }
    $Pack = (Resolve-Path $Pack).Path
    foreach ($folder in $Pack, (Join-Path $Pack 'minecraft'), (Join-Path $Pack '.minecraft')) {
        if (Test-Path (Join-Path $folder 'config\tectonic.json')) { return $folder }
    }
    throw "No config\tectonic.json in $Pack. A run's values are Tectonic's: the mods must include Tectonic, and the game must have started once with it."
}

$Origin = "http://localhost:$Port"
$Page    = Join-Path $RepoRoot 'page\preview.html'
$IdleMs  = 90000

function Get-PackTectonic([string]$Pack) {
    $settings = [ordered]@{}
    $duplicates = @()
    $group = ''; $comment = ''
    foreach ($line in [IO.File]::ReadAllLines((Join-Path $Pack 'config\tectonic.json'))) {
        if ($line -match '^\s*//\s*(.*)$') { $comment = $Matches[1]; continue }
        if ($line -match '^\s*"([\w-]+)"\s*:\s*\{') { $group = $Matches[1]; $comment = ''; continue }
        if ($line -match '^\s*"([\w-]+)"\s*:\s*(-?[0-9.eE+-]+|true|false)\s*,?\s*$') {
            $key, $raw = $Matches[1], $Matches[2]
            if ($key -eq 'minor_version') { $comment = ''; continue }
            if ($settings.Contains($key)) { $duplicates += $key }
            else {
                $switch = $raw -in 'true', 'false'
                $settings[$key] = @{ key = $key; group = $group; kind = $(if ($switch) { 'switch' } else { 'number' })
                    value = $(if ($switch) { [double]($raw -eq 'true') } else { [double]::Parse($raw, [Globalization.CultureInfo]::InvariantCulture) })
                    hint = $comment }
            }
        }
        $comment = ''
    }
    foreach ($key in $duplicates) { $settings.Remove($key) }
    @{ settings = @($settings.Values); duplicates = @($duplicates | Select-Object -Unique) }
}

$listener = [Net.HttpListener]::new()
$listener.Prefixes.Add("$Origin/")
try { $listener.Start() } catch { return }

try {
    $Pack = Resolve-Pack $Pack
    if (-not $Dir) { $Dir = $DefaultDir }
    # Full paths: the run happens on another thread, whose current folder is not this one's.
    $Dir = [IO.Path]::GetFullPath($Dir)
    if (-not $Out) { $Out = Join-Path $Dir 'out' }
    $Out = [IO.Path]::GetFullPath($Out)
    if (-not $Exports) { $Exports = Join-Path $RepoRoot 'run\exports' }
    $Exports = [IO.Path]::GetFullPath($Exports)
} catch { $listener.Stop(); throw }

function Send-Bytes($context, [int]$status, [byte[]]$bytes, [string]$type) {
    $context.Response.StatusCode = $status
    $context.Response.ContentType = $type
    # A preview is replaced in place, so the browser must never reuse an old copy.
    $context.Response.Headers['Cache-Control'] = 'no-store'
    try {
        $context.Response.OutputStream.Write($bytes, 0, $bytes.Length)
        $context.Response.Close()
    } catch { $context.Response.Abort() }
}

function Send-Reply($context, [int]$status, [string]$body = '{}', [string]$type = 'application/json') {
    Send-Bytes $context $status ([Text.Encoding]::UTF8.GetBytes($body)) "$type; charset=utf-8"
}

# A shell of its own rather than a thread job: Windows PowerShell has none.
$Run = $null
$LastFailure = $null
$LastStopped = $false

function Stop-RunJava {
    Get-CimInstance Win32_Process -Filter "ParentProcessId=$PID AND Name = 'world-preview.exe'" |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

function Get-Driver {
    $driverDir = Join-Path $RepoRoot 'driver'
    $exe = Join-Path $driverDir 'target\release\world-preview.exe'
    $stale = -not (Test-Path $exe)
    if (-not $stale) {
        $built = (Get-Item $exe).LastWriteTime
        $targetDir = Join-Path $driverDir 'target'
        $stale = [bool](Get-ChildItem $driverDir -Recurse -File | Where-Object {
            -not $_.FullName.StartsWith($targetDir, [StringComparison]::OrdinalIgnoreCase) -and $_.LastWriteTime -gt $built
        } | Select-Object -First 1)
    }
    if ($stale) {
        if (-not (Get-Command cargo -CommandType Application -ErrorAction SilentlyContinue)) {
            throw 'The driver has to be built and cargo was not found. Install Rust from https://rustup.rs'
        }
        Write-Host 'Building the world-preview driver'
        $previous = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try { & cargo build --release -q --manifest-path (Join-Path $driverDir 'Cargo.toml') 2>&1 | ForEach-Object { Write-Host $_ } }
        finally { $ErrorActionPreference = $previous }
        if ($LASTEXITCODE -ne 0) { throw "The world-preview driver did not build (cargo exited with $LASTEXITCODE)." }
    }
    $exe
}
$Driver = Get-Driver

function Complete-Preview {
    $shell, $handle, $context, $stopped = $script:Run.Shell, $script:Run.Handle, $script:Run.Context, $script:Run.Stopped
    $script:Run = $null
    $failure = $null
    try { $null = $shell.EndInvoke($handle) }
    catch {
        $inner = $_.Exception
        while ($inner.InnerException) { $inner = $inner.InnerException }
        $failure = $inner.Message
    }
    if ($stopped) { $failure = $null }
    $script:LastFailure = $failure
    $script:LastStopped = [bool]$stopped
    $shell.Dispose()
    try {
        if ($failure) { Send-Reply $context 500 (ConvertTo-Json @{ error = $failure }) }
        else { Send-Reply $context 200 (ConvertTo-Json @{ stopped = [bool]$stopped }) }
    } catch { }
}

function Test-PreviewEnded {
    if (-not $script:Run) { return $false }
    if (-not $script:Run.Handle.IsCompleted) {
        if ($script:Run.Stopped) { Stop-RunJava }
        return $false
    }
    Complete-Preview
    return $true
}

$parent = if ($ParentPid) { Get-Process -Id $ParentPid -ErrorAction SilentlyContinue }
if ($ParentPid -and -not $parent) { $listener.Stop(); return }
try {
    :serve while ($true) {
        $null = Test-PreviewEnded
        $pending = $listener.GetContextAsync()
        $idle = [Diagnostics.Stopwatch]::StartNew()
        while (-not $pending.Wait(300)) {
            if (Test-PreviewEnded) { $idle.Restart() }
            if ($parent -and $parent.HasExited) { break serve }
            if (-not $Run -and $idle.ElapsedMilliseconds -gt $IdleMs) { break serve }
        }
        $context = $pending.Result
        try {
            $request = $context.Request
            $method = $request.HttpMethod
            $path = $request.Url.AbsolutePath

            if ($method -eq 'GET' -and $path -eq '/') {
                Send-Reply $context 200 ([IO.File]::ReadAllText($Page)) 'text/html'
            }
            elseif ($method -eq 'GET' -and $path -eq '/api/ping') {
                # As text: the number is too long for JavaScript to hold exactly.
                Send-Reply $context 200 "{`"page`":`"$([IO.File]::GetLastWriteTimeUtc($Page).Ticks)`"}"
            }
            elseif ($method -eq 'GET' -and $path -eq '/api/preview/config') {
                Send-Reply $context 200 (ConvertTo-Json (Get-PackTectonic $Pack) -Depth 4)
            }
            elseif ($method -eq 'GET' -and $path -eq '/api/preview/run') {
                $state = if ($Run) {
                    @{ running = $true; seed = $Run.Seed; samples = $Run.Samples; detail = $Run.Detail; tectonic = $Run.Tectonic
                       seconds = [int]((Get-Date) - $Run.Started).TotalSeconds }
                } else { @{ running = $false; error = $LastFailure; stopped = $LastStopped } }
                Send-Reply $context 200 (ConvertTo-Json $state)
            }
            elseif ($method -eq 'GET' -and $path -match '^/preview/data/(((coarse-\d+|partial)-)?(heights|biomes)\.bin|preview\.json|coarse\.json|partial\.json|progress\.json|run\.json|section\.json|section-\d\.bin|ores\.json|structures\.json|timing\.json)$') {
                $file = Join-Path $Out $Matches[1]
                if (Test-Path $file) { Send-Bytes $context 200 ([IO.File]::ReadAllBytes($file)) 'application/octet-stream' }
                else { Send-Reply $context 404 }
            }
            elseif ($method -ne 'POST' -or $request.Headers['Origin'] -ne $Origin) {
                # Only our own page may start anything, not another site open in the browser.
                Send-Reply $context 403
            }
            elseif ($path -eq '/api/preview') {
                $body = [IO.StreamReader]::new($request.InputStream, [Text.Encoding]::UTF8).ReadToEnd() | ConvertFrom-Json
                $seed = [string]$body.seed
                $tectonic = @{}; $asked = @{}
                $kinds = @{}
                foreach ($setting in (Get-PackTectonic $Pack).settings) { $kinds[$setting.key] = $setting.kind }
                $valid = $seed -match '^[\w -]{1,64}$'
                foreach ($entry in $body.tectonic.PSObject.Properties) {
                    $number = $entry.Value -as [double]
                    if (-not $kinds.ContainsKey($entry.Name) -or $null -eq $number) { $valid = $false; continue }
                    $asked[$entry.Name] = $number
                    $tectonic[$entry.Name] = if ($kinds[$entry.Name] -eq 'switch') { $number -ne 0 } else { $number }
                }
                $samples = if ($null -eq $body.samples) { 512 } else { $body.samples -as [int] }
                if ($samples -lt 256 -or $samples -gt 4096 -or $samples % 256) { $valid = $false }
                $detail = if ($null -eq $body.detail) { 16 } else { $body.detail -as [int] }
                if ($detail -notin 16, 32, 64) { $valid = $false }
                if ($samples -gt 2048 -and $detail -eq 16) { $valid = $false }
                if (-not $valid) { Send-Reply $context 400 }
                elseif ($Run) { Send-Reply $context 409 (ConvertTo-Json @{ error = 'A preview is already being computed.' }) }
                else {
                    Remove-Item (Join-Path $Out 'coarse.json'), (Join-Path $Out 'progress.json'), (Join-Path $Out 'partial.json') -ErrorAction SilentlyContinue
                    $arguments = @('--repo', $RepoRoot, '--pack', $Pack, '--dir', $Dir, '--out', $Out, '--seed', $seed,
                                   '--samples', "$samples", '--step', '16', '--detail', "$detail")
                    foreach ($key in $tectonic.Keys) {
                        $value = $tectonic[$key]
                        $text = if ($value -is [bool]) { "$value".ToLower() } else { ([double]$value).ToString([Globalization.CultureInfo]::InvariantCulture) }
                        $arguments += '--tectonic', "$key=$text"
                    }
                    $shell = [powershell]::Create()
                    $null = $shell.AddScript({
                        param($exe, $arguments)
                        $errors = @(& $exe @arguments 2>&1 | Where-Object { $_ -is [Management.Automation.ErrorRecord] } | ForEach-Object { $_.Exception.Message })
                        if ($LASTEXITCODE -ne 0) {
                            if ($errors.Count) { throw ($errors -join "`n") }
                            throw "The world-preview driver failed (code $LASTEXITCODE)."
                        }
                    })
                    $null = $shell.AddArgument($Driver)
                    $null = $shell.AddArgument($arguments)
                    $Run = @{ Shell = $shell; Handle = $shell.BeginInvoke(); Context = $context
                              Seed = $seed; Samples = $samples; Detail = $detail; Tectonic = $asked; Started = Get-Date }
                }
            }
            elseif ($path -eq '/api/preview/stop') {
                if ($Run) { $Run.Stopped = $true; Stop-RunJava }
                Send-Reply $context 200
            }
            elseif ($path -match '^/api/preview/export/([\w-]{1,90})/((biomes|flat|slope|cliffs|vegetation|height|temperature|structures)(-3d)?\.png|section\.png|export\.json)$') {
                $folder = Join-Path $Exports $Matches[1]
                $name = $Matches[2]
                if ($request.ContentLength64 -gt 64MB) { Send-Reply $context 413 }
                else {
                    $null = New-Item -ItemType Directory -Force $folder
                    $file = [IO.File]::Create((Join-Path $folder $name))
                    try { $request.InputStream.CopyTo($file) } finally { $file.Dispose() }
                    Send-Reply $context 200 (ConvertTo-Json @{ folder = $folder })
                }
            }
            elseif ($path -match '^/api/preview/export/([\w-]{1,90})/open$') {
                $folder = Join-Path $Exports $Matches[1]
                if (Test-Path $folder -PathType Container) {
                    Start-Process explorer.exe -ArgumentList "`"$folder`""
                    Send-Reply $context 200
                }
                else { Send-Reply $context 404 }
            }
            else {
                Send-Reply $context 404
            }
        } catch {
            try { Send-Reply $context 500 (ConvertTo-Json @{ error = $_.Exception.Message }) } catch { }
        }
    }
} finally {
    $listener.Stop()
    if ($Run) {
        Stop-RunJava
        $null = $Run.Handle.AsyncWaitHandle.WaitOne()
    }
}
