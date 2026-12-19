import { loadConfigFromEnv } from './config.ts';
import { MorphStageKernelServer } from './server/http-server.ts';

async function main(): Promise<void> {
  const config = loadConfigFromEnv(process.env);
  const kernel = new MorphStageKernelServer(config);
  const info = await kernel.start();

  // Never print raw auth tokens to stdout/stderr!
  process.stdout.write(
    `${JSON.stringify({
      event: 'kernel.listening',
      baseUrl: info.baseUrl,
      wsUrl: info.wsUrl,
      pid: process.pid,
      platform: process.platform,
      arch: process.arch,
    })}\n`
  );

  let shuttingDown = false;
  const shutdown = async (signal: string) => {
    if (shuttingDown) {
      return;
    }
    shuttingDown = true;
    kernel.logger.info('lifecycle', 'Received shutdown signal', { signal });
    try {
      await kernel.stop();
    } finally {
      process.exit(0);
    }
  };

  kernel.setShutdownHandler(() => void shutdown('HTTP_SHUTDOWN'));
  process.once('SIGINT', () => void shutdown('SIGINT'));
  process.once('SIGTERM', () => void shutdown('SIGTERM'));
  // Windows Ctrl+Break graceful shutdown support (Stage 4 desktop portability)
  if (process.platform === 'win32') {
    process.once('SIGBREAK', () => void shutdown('SIGBREAK'));
  }
}

void main().catch((err) => {
  const message = err instanceof Error ? err.message : String(err);
  process.stderr.write(`MorphStage kernel failed to start: ${message}\n`);
  process.exit(1);
});
