param(
    [string]$WorkingDir = "",
    [switch]$StartMinimized
)

if ([string]::IsNullOrWhiteSpace($WorkingDir)) {
    $WorkingDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
}

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type -Name ConsoleWin32 -Namespace NebulaInk -MemberDefinition @"
[DllImport("kernel32.dll")]
public static extern IntPtr GetConsoleWindow();
[DllImport("user32.dll")]
public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
"@ -ErrorAction SilentlyContinue

try {
    $consoleHwnd = [NebulaInk.ConsoleWin32]::GetConsoleWindow()
    if ($consoleHwnd -ne [IntPtr]::Zero) {
        [void][NebulaInk.ConsoleWin32]::ShowWindow($consoleHwnd, 0)
    }
} catch {}

[System.Windows.Forms.Application]::EnableVisualStyles()

$emDash = [char]0x2014
$bullet = [char]0x25CF
$circle = [char]0x25CB

function New-ServerIcon {
    $bmp = New-Object System.Drawing.Bitmap(64, 64)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias

    $bgBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 15, 23, 42))
    $borderPen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(255, 16, 185, 129), 3)
    $g.FillEllipse($bgBrush, 4, 4, 56, 56)
    $g.DrawEllipse($borderPen, 4, 4, 56, 56)

    $rackBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 30, 41, 59))
    $rackPen = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb(255, 148, 163, 184), 2)
    $g.FillRectangle($rackBrush, 16, 18, 32, 11)
    $g.DrawRectangle($rackPen, 16, 18, 32, 11)
    $g.FillRectangle($rackBrush, 16, 35, 32, 11)
    $g.DrawRectangle($rackPen, 16, 35, 32, 11)

    $ledBrush = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 16, 185, 129))
    $g.FillEllipse($ledBrush, 20, 21, 5, 5)
    $g.FillEllipse($ledBrush, 20, 38, 5, 5)

    $g.Dispose()
    return [System.Drawing.Icon]::FromHandle($bmp.GetHicon())
}

$serverIcon = New-ServerIcon

$form = New-Object System.Windows.Forms.Form
$form.Text = "NebulaInk Server $emDash Porta 8765"
$form.Size = New-Object System.Drawing.Size(520, 360)
$form.MinimumSize = New-Object System.Drawing.Size(480, 320)
$form.StartPosition = [System.Windows.Forms.FormStartPosition]::CenterScreen
$form.BackColor = [System.Drawing.Color]::FromArgb(255, 15, 23, 42)
$form.ForeColor = [System.Drawing.Color]::FromArgb(255, 248, 250, 252)
$form.Icon = $serverIcon
$form.ShowInTaskbar = $true

if ($StartMinimized) {
    $form.WindowState = [System.Windows.Forms.FormWindowState]::Minimized
}

$titleLabel = New-Object System.Windows.Forms.Label
$titleLabel.Text = "NebulaInk Server (WebSocket 8765 + Web 5173)"
$titleLabel.Font = New-Object System.Drawing.Font("Segoe UI", 12, [System.Drawing.FontStyle]::Bold)
$titleLabel.ForeColor = [System.Drawing.Color]::FromArgb(255, 248, 250, 252)
$titleLabel.Location = New-Object System.Drawing.Point(16, 14)
$titleLabel.AutoSize = $true
$form.Controls.Add($titleLabel)

$statusLabel = New-Object System.Windows.Forms.Label
$statusLabel.Text = "$bullet Iniciando servidor local..."
$statusLabel.Font = New-Object System.Drawing.Font("Segoe UI", 9.5, [System.Drawing.FontStyle]::Regular)
$statusLabel.ForeColor = [System.Drawing.Color]::FromArgb(255, 52, 211, 153)
$statusLabel.Location = New-Object System.Drawing.Point(16, 40)
$statusLabel.AutoSize = $true
$form.Controls.Add($statusLabel)

$logBox = New-Object System.Windows.Forms.TextBox
$logBox.Multiline = $true
$logBox.ReadOnly = $true
$logBox.ScrollBars = [System.Windows.Forms.ScrollBars]::Vertical
$logBox.BackColor = [System.Drawing.Color]::FromArgb(255, 2, 6, 23)
$logBox.ForeColor = [System.Drawing.Color]::FromArgb(255, 203, 213, 225)
$logBox.Font = New-Object System.Drawing.Font("Consolas", 9)
$logBox.Location = New-Object System.Drawing.Point(16, 68)
$logBox.Size = New-Object System.Drawing.Size(472, 195)
$logBox.Anchor = [System.Windows.Forms.AnchorStyles]::Top -bor [System.Windows.Forms.AnchorStyles]::Bottom -bor [System.Windows.Forms.AnchorStyles]::Left -bor [System.Windows.Forms.AnchorStyles]::Right
$form.Controls.Add($logBox)

$openWebBtn = New-Object System.Windows.Forms.Button
$openWebBtn.Text = "Abrir Caderno Web (5173)"
$openWebBtn.Font = New-Object System.Drawing.Font("Segoe UI", 9, [System.Drawing.FontStyle]::Bold)
$openWebBtn.BackColor = [System.Drawing.Color]::FromArgb(255, 37, 99, 235)
$openWebBtn.ForeColor = [System.Drawing.Color]::White
$openWebBtn.FlatStyle = [System.Windows.Forms.FlatStyle]::Flat
$openWebBtn.Location = New-Object System.Drawing.Point(16, 274)
$openWebBtn.Size = New-Object System.Drawing.Size(185, 34)
$openWebBtn.Anchor = [System.Windows.Forms.AnchorStyles]::Bottom -bor [System.Windows.Forms.AnchorStyles]::Left
$openWebBtn.Add_Click({
    Start-Process "http://localhost:5173"
})
$form.Controls.Add($openWebBtn)

$stopBtn = New-Object System.Windows.Forms.Button
$stopBtn.Text = "Desligar Servidor"
$stopBtn.Font = New-Object System.Drawing.Font("Segoe UI", 9, [System.Drawing.FontStyle]::Bold)
$stopBtn.BackColor = [System.Drawing.Color]::FromArgb(255, 220, 38, 38)
$stopBtn.ForeColor = [System.Drawing.Color]::White
$stopBtn.FlatStyle = [System.Windows.Forms.FlatStyle]::Flat
$stopBtn.Location = New-Object System.Drawing.Point(338, 274)
$stopBtn.Size = New-Object System.Drawing.Size(150, 34)
$stopBtn.Anchor = [System.Windows.Forms.AnchorStyles]::Bottom -bor [System.Windows.Forms.AnchorStyles]::Right
$stopBtn.Add_Click({
    $form.Close()
})
$form.Controls.Add($stopBtn)

$notifyIcon = New-Object System.Windows.Forms.NotifyIcon
$notifyIcon.Icon = $serverIcon
$notifyIcon.Text = "NebulaInk Server (8765 / 5173)"
$notifyIcon.Visible = $true

$trayMenu = New-Object System.Windows.Forms.ContextMenuStrip
$menuShow = $trayMenu.Items.Add("Mostrar Painel do Servidor")
$menuWeb = $trayMenu.Items.Add("Abrir Caderno Web (localhost:5173)")
$trayMenu.Items.Add("-") | Out-Null
$menuQuit = $trayMenu.Items.Add("Desligar Servidor")

$menuShow.Add_Click({
    $form.Show()
    $form.WindowState = [System.Windows.Forms.FormWindowState]::Normal
    $form.Activate()
})
$menuWeb.Add_Click({
    Start-Process "http://localhost:5173"
})
$menuQuit.Add_Click({
    $form.Close()
})
$notifyIcon.ContextMenuStrip = $trayMenu
$notifyIcon.Add_DoubleClick({
    $form.Show()
    $form.WindowState = [System.Windows.Forms.FormWindowState]::Normal
    $form.Activate()
})

$logFile = Join-Path $env:TEMP "nebulaink-server-live.log"
$errFile = Join-Path $env:TEMP "nebulaink-server-live.err.log"
"" | Set-Content -Path $logFile -Encoding UTF8 -ErrorAction SilentlyContinue
"" | Set-Content -Path $errFile -Encoding UTF8 -ErrorAction SilentlyContinue

$script:serverProc = Start-Process -FilePath "node.exe" `
    -ArgumentList "--experimental-strip-types", "scripts/run-server.ts" `
    -WorkingDirectory $WorkingDir `
    -WindowStyle Hidden `
    -RedirectStandardOutput $logFile `
    -RedirectStandardError $errFile `
    -PassThru

$logBox.AppendText("[Orquestrador] Servidor Node iniciado (PID $($script:serverProc.Id))`r`n")

$script:lastLogLength = 0
$script:lastErrLength = 0

function Read-NewLogContent([string]$filePath, [ref]$lastOffset) {
    if (-not (Test-Path $filePath)) { return }
    try {
        $fs = New-Object System.IO.FileStream($filePath, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
        if ($fs.Length -gt $lastOffset.Value) {
            $fs.Seek($lastOffset.Value, [System.IO.SeekOrigin]::Begin) | Out-Null
            $sr = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8)
            $chunk = $sr.ReadToEnd()
            $lastOffset.Value = $fs.Position
            $sr.Close()
            if (-not [string]::IsNullOrWhiteSpace($chunk)) {
                $clean = $chunk -replace '\x1b\[[0-9;]*[a-zA-Z]', ''
                foreach ($line in ($clean -split "\r?\n")) {
                    if (-not [string]::IsNullOrWhiteSpace($line)) {
                        $logBox.AppendText("$line`r`n")
                        if ($line -match "8765" -or $line -match "5173") {
                            $statusLabel.Text = "$bullet Servidor Online $emDash Porta 8765 (Sync/SQLite) & Porta 5173 (Web)"
                        }
                    }
                }
            }
        }
        $fs.Close()
    } catch {}
}

$uiTimer = New-Object System.Windows.Forms.Timer
$uiTimer.Interval = 250
$uiTimer.Add_Tick({
    Read-NewLogContent $logFile ([ref]$script:lastLogLength)
    Read-NewLogContent $errFile ([ref]$script:lastErrLength)
    if ($null -ne $script:serverProc -and $script:serverProc.HasExited) {
        $statusLabel.Text = "$circle Servidor encerrado (exit code $($script:serverProc.ExitCode))"
        $statusLabel.ForeColor = [System.Drawing.Color]::FromArgb(255, 248, 113, 113)
    }
})
$uiTimer.Start()

function Stop-ServerProcessTree {
    $uiTimer.Stop()
    $notifyIcon.Visible = $false
    $notifyIcon.Dispose()
    if ($null -ne $script:serverProc -and -not $script:serverProc.HasExited) {
        try {
            & taskkill.exe /F /T /PID $script:serverProc.Id 2>$null | Out-Null
        } catch {}
    }
    try {
        $conns = Get-NetTCPConnection -LocalPort 8765, 5173 -State Listen -ErrorAction SilentlyContinue
        foreach ($c in $conns) {
            if ($c.OwningProcess -gt 0) {
                Stop-Process -Id $c.OwningProcess -Force -ErrorAction SilentlyContinue
            }
        }
    } catch {}
}

$form.Add_FormClosing({
    Stop-ServerProcessTree
})

$form.Add_Shown({
    if (-not $StartMinimized) {
        try {
            [void][NebulaInk.ConsoleWin32]::ShowWindow($form.Handle, 5)
            [void][NebulaInk.ConsoleWin32]::ShowWindow($form.Handle, 9)
        } catch {}
        $form.WindowState = [System.Windows.Forms.FormWindowState]::Normal
        $form.Activate()
    }
})

[System.Windows.Forms.Application]::Run($form)
