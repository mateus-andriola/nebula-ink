/**
 * Orquestrador do NebulaInk (Servidor + Aplicativo Desktop).
 *
 * Inicia o Servidor (WebSocket 8765 + Web 5173 + ADB Tunnel) e o Aplicativo Desktop (Tauri)
 * como processos e janelas independentes na Barra de Tarefas e na Bandeja do Sistema (System Tray),
 * permitindo fechar/desligar um ou outro separadamente a qualquer momento.
 */

import { execFileSync, spawn } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const desktopAppDir = path.resolve(__dirname, '..');

type OrchestratorMode = 'all' | 'server' | 'desktop' | 'stop';

function parseMode(): { mode: OrchestratorMode; minimizedServer: boolean; keepAlive: boolean } {
  const args = process.argv.slice(2).map((a) => a.toLowerCase());
  const minimizedServer = args.includes('--minimized');
  const keepAlive = args.includes('--keep-alive');
  if (args.includes('server') || args.includes('--server-only')) {
    return { mode: 'server', minimizedServer, keepAlive };
  }
  if (args.includes('desktop') || args.includes('--desktop-only')) {
    return { mode: 'desktop', minimizedServer, keepAlive };
  }
  if (args.includes('stop') || args.includes('--stop')) {
    return { mode: 'stop', minimizedServer, keepAlive };
  }
  return { mode: 'all', minimizedServer, keepAlive };
}

function isServerOnline(port = 8765): Promise<boolean> {
  return new Promise((resolve) => {
    const req = http.get(
      {
        hostname: '127.0.0.1',
        port,
        path: '/api/state',
        timeout: 800,
      },
      (res) => {
        res.resume();
        resolve(res.statusCode === 200);
      }
    );
    req.on('error', () => resolve(false));
    req.on('timeout', () => {
      req.destroy();
      resolve(false);
    });
  });
}

async function waitForServerOnline(maxWaitMs = 12000): Promise<boolean> {
  const start = Date.now();
  while (Date.now() - start < maxWaitMs) {
    if (await isServerOnline(8765)) {
      return true;
    }
    await new Promise((r) => setTimeout(r, 300));
  }
  return false;
}

function isDesktopExeRunning(): boolean {
  if (process.platform !== 'win32') return false;
  try {
    const out = execFileSync(
      'tasklist.exe',
      ['/FI', 'IMAGENAME eq digital-notebook-desktop.exe', '/NH'],
      { encoding: 'utf8' }
    );
    return out.toLowerCase().includes('digital-notebook-desktop.exe');
  } catch {
    return false;
  }
}

function resolveDesktopBinaryPath(): string | null {
  const releaseExe = path.join(
    desktopAppDir,
    'src-tauri',
    'target',
    'release',
    'digital-notebook-desktop.exe'
  );
  const debugExe = path.join(
    desktopAppDir,
    'src-tauri',
    'target',
    'debug',
    'digital-notebook-desktop.exe'
  );

  if (fs.existsSync(releaseExe)) return releaseExe;
  if (fs.existsSync(debugExe)) return debugExe;
  return null;
}

function launchServerTaskbarWindow(minimized: boolean): void {
  const psScript = path.join(__dirname, 'server-taskbar-host.ps1');
  const psArgs = [
    '-NoProfile',
    '-ExecutionPolicy',
    'Bypass',
    '-File',
    psScript,
    '-WorkingDir',
    desktopAppDir,
  ];
  if (minimized) {
    psArgs.push('-StartMinimized');
  }

  const child = spawn('powershell.exe', psArgs, {
    cwd: desktopAppDir,
    stdio: ['pipe', 'ignore', 'ignore'],
    windowsHide: false,
  });
  child.unref();
}

function launchDesktopApp(): void {
  const exePath = resolveDesktopBinaryPath();
  if (exePath) {
    console.log(`[Orquestrador] Iniciando NebulaInk Desktop (${path.basename(exePath)})...`);
    const child = spawn(exePath, [], {
      cwd: desktopAppDir,
      stdio: ['pipe', 'ignore', 'ignore'],
      env: {
        ...process.env,
        WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS:
          process.env.WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS || '--no-sandbox',
      },
    });
    child.unref();
    return;
  }

  console.log('[Orquestrador] Binário Tauri não encontrado; iniciando via tauri dev...');
  const child = spawn('cmd.exe', ['/c', 'npx.cmd tauri dev --no-Watch'], {
    cwd: desktopAppDir,
    detached: true,
    stdio: 'ignore',
  });
  child.unref();
}

function stopAll(): void {
  console.log('[Orquestrador] Encerrando instâncias do NebulaInk Desktop e Servidor...');
  try {
    execFileSync('taskkill.exe', ['/F', '/IM', 'digital-notebook-desktop.exe'], {
      stdio: 'ignore',
    });
  } catch {
    // Ignorar se não estiver aberto
  }
  try {
    const netstat = execFileSync('netstat.exe', ['-ano'], { encoding: 'utf8' });
    const pids = new Set<string>();
    for (const line of netstat.split(/\r?\n/)) {
      if (
        (line.includes(':8765 ') || line.includes(':5173 ')) &&
        (line.includes('LISTENING') || line.includes('ESCUTANDO'))
      ) {
        const parts = line.trim().split(/\s+/);
        const pid = parts[parts.length - 1];
        if (pid && /^\d+$/.test(pid) && pid !== '0') {
          pids.add(pid);
        }
      }
    }
    for (const pid of pids) {
      try {
        execFileSync('taskkill.exe', ['/F', '/T', '/PID', pid], { stdio: 'ignore' });
      } catch {
        // Ignorar
      }
    }
  } catch {
    // Ignorar
  }
  console.log('[Orquestrador] Processos encerrados.');
}

async function main(): Promise<void> {
  const { mode, minimizedServer, keepAlive } = parseMode();

  if (mode === 'stop') {
    stopAll();
    return;
  }

  if (mode === 'all' || mode === 'server') {
    const alreadyOnline = await isServerOnline(8765);
    if (alreadyOnline) {
      console.log('[Orquestrador] NebulaInk Server já está ativo na porta 8765.');
    } else {
      console.log('[Orquestrador] Iniciando janela do NebulaInk Server na barra de tarefas...');
      launchServerTaskbarWindow(minimizedServer);
      const ready = await waitForServerOnline(12000);
      if (ready) {
        console.log('[Orquestrador] NebulaInk Server pronto (Porta 8765 / Web 5173).');
      } else {
        console.warn('[Orquestrador] O servidor ainda está inicializando em segundo plano.');
      }
    }
  }

  if (mode === 'all' || mode === 'desktop') {
    if (isDesktopExeRunning()) {
      console.log('[Orquestrador] NebulaInk Desktop já está em execução na barra de tarefas.');
    } else {
      launchDesktopApp();
      console.log('[Orquestrador] NebulaInk Desktop iniciado na barra de tarefas.');
    }
  }

  if (keepAlive) {
    console.log('[Orquestrador] Monitorando processos ativos na barra de tarefas...');
    setInterval(() => {
      // Mantém a sessão ativa enquanto os aplicativos estão abertos
    }, 60000);
  }
}

void main();
