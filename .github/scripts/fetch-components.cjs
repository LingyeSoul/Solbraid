const path = require('node:path');
const os = require('node:os');
const fs = require('node:fs');
const {createHash} = require('node:crypto');
const {execFileSync} = require('node:child_process');
const {readManifest, digestFile, resolveNativeSource} = require('../../tools/component-manifest.cjs');

function download(url, target) {
  execFileSync('curl', ['--fail', '--silent', '--show-error', '--location', '--proto', '=https',
    '--proto-redir', '=https', '--retry', '3', '--connect-timeout', '15', '--max-time', '900',
    '--output', target, url], {stdio: 'inherit'});
}

function checkFile(file, entry) {
  const digest = entry.sha512
    ? digestFile(file, 'sha512', 'base64')
    : digestFile(file);
  if (digest !== (entry.sha512 || entry.sha256)) throw new Error('组件校验失败：' + entry.file);
}

function officialSource(entry, manifest) {
  const name = path.posix.basename(entry.file);
  const terminal = manifest.terminal.find(pkg => pkg.archive === name);
  if (terminal) {
    const shortName = terminal.name.split('/').pop();
    return {url: `https://registry.npmjs.org/${terminal.name}/-/${shortName}-${terminal.version}.tgz`};
  }
  if (entry.file.startsWith('offline/arm64-v8a/')) return resolveNativeSource(manifest, 'arm64-v8a', name);
}

function extractMember(tool, args, dest) {
  const fd = fs.openSync(dest, 'w');
  try { execFileSync(tool, args, {stdio: ['ignore', fd, 'inherit']}); }
  finally { fs.closeSync(fd); }
}

function fetchOfficial(source, target, temp) {
  if (!source.member) return download(source.url, target);
  const archive = path.join(temp, 'upstream-archive');
  download(source.url, archive);
  const checksum = source.sha512hex ? digestFile(archive, 'sha512') : digestFile(archive);
  if (checksum !== (source.sha512hex || source.sha256)) throw new Error('官方归档校验失败：' + source.url);
  extractMember('tar', ['-xOf', archive, source.member], target);
}

function main() {
  const [, , command, manifestFile = 'runtime/components.json', outputDir = '.'] = process.argv;
  if (command && command !== '--pack') throw new Error('未知参数：' + command);
  const manifest = readManifest(manifestFile);
  if (!manifest.buildComponents) {
    const legacy = require('./v1.0.0-components.json');
    if (createHash('sha256').update(JSON.stringify(manifest)).digest('hex') !== legacy.manifestSha256) {
      throw new Error('组件清单缺少 buildComponents。');
    }
    manifest.buildComponents = {'arm64-v8a': legacy['arm64-v8a']};
  }
  const inputs = [
    ...manifest.native['arm64-v8a'].filter(entry => entry.source === 'offline')
      .map(entry => ({file: 'offline/arm64-v8a/' + entry.name, sha256: entry.sha256})),
    ...[manifest.plan, ...manifest.terminal].map(entry =>
      ({file: 'runtime/' + entry.archive, sha256: entry.sha256, sha512: entry.sha512})),
  ].sort((a, b) => a.file < b.file ? -1 : a.file > b.file ? 1 : 0);
  const bundled = inputs.filter(entry => !officialSource(entry, manifest));
  const fingerprint = createHash('sha256').update(JSON.stringify(bundled)).digest('hex');
  const archiveName = 'solbraid-components-arm64-' + fingerprint + '.zip';
  if (command === '--pack') {
    for (const entry of bundled) checkFile(path.join('downloads', entry.file), entry);
    const dest = path.resolve(outputDir, archiveName);
    const staging = fs.mkdtempSync(path.join(path.dirname(dest), '.pack-'));
    try {
      const archive = path.join(staging, archiveName);
      const files = bundled.map(entry => entry.file);
      if (process.platform === 'win32') execFileSync('tar.exe', ['-a', '-cf', archive, ...files], {cwd: 'downloads'});
      else execFileSync('zip', ['-q', archive, ...files], {cwd: 'downloads'});
      fs.renameSync(archive, dest);
    } finally { fs.rmSync(staging, {recursive: true, force: true}); }
    console.log(dest);
    return;
  }

  const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'solbraid-components-'));
  try {
    let base, archive, rebuildInstaller = false;
    if (process.env.COMPONENTS_URL) {
      base = new URL(process.env.COMPONENTS_URL);
      if (base.protocol !== 'https:' || base.username || base.password || base.search || base.hash) {
        throw new Error('SOLBRAID_COMPONENTS_URL 必须是无凭据的 HTTPS 目录地址。');
      }
      if (!base.pathname.endsWith('/')) base.pathname += '/';
    } else if (bundled.length) {
      const draftId = execFileSync('gh', ['api', '--paginate', 'repos/{owner}/{repo}/releases?per_page=100',
        '--jq', '.[] | select(.draft and .tag_name == "ci-components") | .id'], {encoding: 'utf8'}).trim();
      if (!/^\d+$/.test(draftId)) throw new Error('无法定位 ci-components 构建组件草稿。');
      const assets = JSON.parse(execFileSync('gh', ['api', '--paginate', '--slurp',
        `repos/{owner}/{repo}/releases/${draftId}/assets?per_page=100`], {encoding: 'utf8'})).flat();
      let asset = assets.find(item => item.name === archiveName && item.state === 'uploaded');
      if (!asset) {
        // Reuse a previous bundle only when every unchanged component still
        // matches the current manifest. The installer is reproducibly rebuilt
        // from pinned Ubuntu packages and must match its expected digest too.
        asset = assets.filter(item => /^solbraid-components-arm64-[a-f0-9]{64}\.zip$/.test(item.name) && item.state === 'uploaded')
          .sort((a, b) => String(b.updated_at).localeCompare(String(a.updated_at)))[0];
        if (!asset) throw new Error('No component bundle is available to seed the pinned installer rebuild: ' + archiveName);
        rebuildInstaller = true;
        console.log('Rebuilding the pinned installer from verified bundle inputs: ' + asset.name);
      }
      const assetId = String(asset.id);
      if (!/^\d+$/.test(assetId)) throw new Error('Invalid component asset identity');
      archive = path.join(temp, archiveName);
      const fd = fs.openSync(archive, 'wx');
      try {
        execFileSync('gh', ['api', '-H', 'Accept: application/octet-stream', `repos/{owner}/{repo}/releases/assets/${assetId}`],
          {stdio: ['ignore', fd, 'inherit']});
      } finally { fs.closeSync(fd); }
    }
    for (const entry of inputs) {
      if (rebuildInstaller && entry.file === 'offline/arm64-v8a/libpayload_tools.so') continue;
      const target = path.join('downloads', entry.file);
      fs.mkdirSync(path.dirname(target), {recursive: true});
      const tmp = target + '.part';
      try {
        const source = officialSource(entry, manifest);
        if (source) fetchOfficial(source, tmp, temp);
        else if (base) download(new URL(entry.file, base).href, tmp);
        else extractMember('unzip', ['-p', archive, entry.file], tmp);
        checkFile(tmp, entry);
        fs.renameSync(tmp, target);
      } finally { fs.rmSync(tmp, {force: true}); }
    }
    if (rebuildInstaller) {
      execFileSync('bash', [path.resolve('tools/build-installer-tools.sh'), 'arm64'], {stdio: 'inherit'});
      const installer = inputs.find(entry => entry.file === 'offline/arm64-v8a/libpayload_tools.so');
      if (!installer) throw new Error('Installer payload is missing from the component manifest');
      checkFile(path.join('downloads', installer.file), installer);
      execFileSync(process.execPath, [__filename, '--pack', manifestFile, temp], {stdio: 'inherit'});
      execFileSync('gh', ['release', 'upload', 'ci-components', path.join(temp, archiveName), '--clobber'], {stdio: 'inherit'});
    }
  } finally { fs.rmSync(temp, {recursive: true, force: true}); }
}

try { main(); }
catch (error) { console.error(error.message); process.exitCode = 1; }
