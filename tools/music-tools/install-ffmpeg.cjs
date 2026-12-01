'use strict';
const fs = require('node:fs');
const path = require('node:path');
const { createHash } = require('node:crypto');
const { execFileSync, spawnSync } = require('node:child_process');
const { finished } = require('node:stream/promises');
const { createReadStream } = require('node:fs');

const tools = path.join(process.env.LOCALAPPDATA, 'EmotecraftMusic');
const ffmpeg = path.join(tools, 'ffmpeg.exe');
const wheelUrl = 'https://files.pythonhosted.org/packages/2c/c6/fa760e12a2483469e2bf5058c5faff664acf66cadb4df2ad6205b016a73d/imageio_ffmpeg-0.6.0-py3-none-win_amd64.whl';
const wheelSha256 = '02fa47c83703c37df6bfe4896aab339013f62bf02c5ebf2dce6da56af04ffc0a';

async function installFfmpeg() {
  if (fs.existsSync(ffmpeg) || spawnSync('ffmpeg', ['-version'], { stdio: 'ignore' }).status === 0) return;
  console.log('Installing FFmpeg for audio conversion...');
  fs.mkdirSync(tools, { recursive: true });
  const work = fs.mkdtempSync(path.join(tools, 'ffmpeg-'));
  try {
    const archive = path.join(work, 'ffmpeg.zip');
    execFileSync('curl.exe', ['--fail', '--location', '--silent', '--show-error', '--max-time', '120', '--output', archive, wheelUrl], { stdio: 'inherit' });
    const hash = createHash('sha256');
    const file = createReadStream(archive);
    file.on('data', chunk => hash.update(chunk));
    await finished(file);
    if (hash.digest('hex') !== wheelSha256) throw new Error('FFmpeg archive checksum mismatch.');
    execFileSync('tar.exe', ['-xf', archive, '-C', work]);
    const binaries = path.join(work, 'imageio_ffmpeg', 'binaries');
    const name = fs.readdirSync(binaries).find(entry => /^ffmpeg.*\.exe$/i.test(entry));
    if (!name) throw new Error('FFmpeg executable not found in the archive.');
    fs.renameSync(path.join(binaries, name), ffmpeg);
  } finally {
    fs.rmSync(work, { recursive: true, force: true });
  }
}

installFfmpeg().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
