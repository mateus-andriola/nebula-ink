/**
 * Inicializador programático do Servidor NebulaInk (Vite 5173 + WebSocket/SQLite 8765).
 * Diferente do CLI interativo do Vite, não encerra quando executado sem TTY/stdin (em janela GUI/Taskbar).
 */

import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createServer } from 'vite';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const desktopAppDir = path.resolve(__dirname, '..');

async function startPersistentServer(): Promise<void> {
  process.chdir(desktopAppDir);
  const viteServer = await createServer({
    root: desktopAppDir,
    configFile: path.join(desktopAppDir, 'vite.config.ts'),
    clearScreen: false,
  });

  await viteServer.listen();
  const resolvedUrls = viteServer.resolvedUrls;
  const localUrl = resolvedUrls?.local[0] ?? 'http://localhost:5173/';
  console.log(`[NebulaInk Server] Interface Web ativa em ${localUrl}`);

  const shutdown = async (): Promise<void> => {
    console.log('[NebulaInk Server] Encerrando servidor...');
    try {
      await viteServer.close();
    } catch {
      // Ignorar erro no fechamento
    }
    process.exit(0);
  };

  process.on('SIGINT', () => void shutdown());
  process.on('SIGTERM', () => void shutdown());
}

void startPersistentServer().catch((err) => {
  console.error('[NebulaInk Server] Falha fatal ao iniciar:', err);
  process.exit(1);
});
