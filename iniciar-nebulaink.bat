@echo off
cd /d "%~dp0desktop-app"
node --experimental-strip-types scripts/orchestrator.ts %*
