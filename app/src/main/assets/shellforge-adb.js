#!/opt/node/bin/node
// shellforge-adb: a bridge between coding agents and a test Android device.
//
//   shellforge-adb status
//   shellforge-adb install app-debug.apk
//   shellforge-adb launch com.example.app
//   shellforge-adb crashes com.example.app
//   shellforge-adb ui
//   shellforge-adb screenshot
//   shellforge-adb tap 540 1200
//   shellforge-adb mcp            (an MCP server on stdio, for agents)
//
// Pair and connect from AKN Foundry's Settings → Device testing → ADB Test Device screen. This
// command uses the same Debian android-tools-adb and the same persistent ~/.android key.
// Installed by AKN Foundry; changes here are overwritten.
'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');

const VERSION = '1';
const TMP = path.join(process.cwd(), '.shellforge', 'adb');
// Debian's package installs /usr/bin/adb. Using the absolute path survives an agent whose PATH
// does not include /usr/bin; re-checked after the first-use install.
function adbPath() {
  return fs.existsSync('/usr/bin/adb') ? '/usr/bin/adb' : 'adb';
}

// ---- ADB ---------------------------------------------------------------------------------------

function commandExists(name) {
  const result = spawnSync('sh', ['-c', 'command -v ' + name], { encoding: 'utf8' });
  return result.status === 0 && String(result.stdout || '').trim() !== '';
}

function ensureAdb() {
  const home = os.homedir() || '/root';
  const android = path.join(home, '.android');
  try {
    fs.mkdirSync(android, { recursive: true, mode: 0o700 });
    fs.chmodSync(android, 0o700);
  } catch (e) {
    // A read-only home is unusual; adb will report the real problem if it cannot write its key.
  }
  if (fs.existsSync('/usr/bin/adb') || commandExists('adb')) return;

  process.stderr.write('shellforge-adb: installing android-tools-adb (one time)…\n');
  const install = spawnSync(
    'sh',
    ['-c', 'export DEBIAN_FRONTEND=noninteractive; apt-get update -qq && { apt-get install -y --no-install-recommends android-tools-adb || apt-get install -y --no-install-recommends adb; }'],
    { encoding: 'utf8', timeout: 900000, maxBuffer: 16 * 1024 * 1024 },
  );
  const output = String(install.stdout || '') + String(install.stderr || '');
  if (install.error) throw new Error('Could not run apt-get: ' + install.error.message);
  if (install.status !== 0 || !(fs.existsSync('/usr/bin/adb') || commandExists('adb'))) {
    const detail = output.trim().split('\n').filter(Boolean).slice(-8).join('\n');
    throw new Error('Could not install android-tools-adb.\n' + (detail || 'apt-get exited with ' + install.status));
  }
  spawnSync(adbPath(), ['start-server'], { encoding: 'utf8', timeout: 60000 });
}

function adb(args, timeout) {
  ensureAdb();
  const result = spawnSync(adbPath(), args, {
    encoding: 'utf8',
    timeout: timeout || 120000,
    maxBuffer: 64 * 1024 * 1024,
  });
  if (result.error) {
    if (result.error.code === 'ETIMEDOUT') throw new Error('adb ' + args.join(' ') + ' timed out.');
    throw new Error('Could not run adb: ' + result.error.message);
  }
  const stdout = String(result.stdout || '');
  const stderr = String(result.stderr || '');
  const out = (stdout + (stderr ? (stdout && !stdout.endsWith('\n') ? '\n' : '') + stderr : '')).trim();
  return { status: result.status, out };
}

function adbText(args, timeout) {
  const result = adb(args, timeout);
  if (result.status !== 0) throw new Error(result.out || ('adb ' + args.join(' ') + ' exited with ' + result.status));
  return result.out;
}

function adbBinary(args, timeout) {
  ensureAdb();
  const result = spawnSync(adbPath(), args, {
    timeout: timeout || 120000,
    maxBuffer: 128 * 1024 * 1024,
  });
  if (result.error) throw new Error('Could not run adb: ' + result.error.message);
  if (result.status !== 0) throw new Error(String(result.stderr || 'adb exited with ' + result.status));
  return result.stdout;
}

function devices() {
  if (!fs.existsSync('/usr/bin/adb') && !commandExists('adb')) return [];
  const result = adb(['devices', '-l'], 30000);
  const list = [];
  result.out.split('\n').forEach((raw) => {
    const line = raw.trim();
    if (!line || line.startsWith('List of devices') || line.startsWith('*')) return;
    const parts = line.split(/\s+/);
    if (parts.length < 2) return;
    if (!['device', 'offline', 'unauthorized', 'connecting', 'recovery', 'sideload', 'bootloader'].includes(parts[1])) return;
    const model = parts.slice(2).find((p) => p.startsWith('model:')) || '';
    list.push({
      serial: parts[0],
      state: parts[1],
      model: model.replace('model:', '').replace(/_/g, ' '),
    });
  });
  return list;
}

function serial(args) {
  ensureAdb();
  if (args && args.serial) return args.serial;
  if (process.env.ANDROID_SERIAL) return process.env.ANDROID_SERIAL;
  const ready = devices().find((d) => d.state === 'device');
  if (ready) return ready.serial;
  const other = devices()[0];
  if (other) throw new Error('The device ' + other.serial + ' is ' + other.state + ', not ready. Unlock it and accept the ADB prompt.');
  throw new Error('No ADB device is connected. Pair and connect from AKN Foundry Settings → Device testing → ADB Test Device, then try again.');
}

function withDevice(args, command) {
  return adb(['-s', serial(args)].concat(command));
}

function deviceText(args, command, timeout) {
  const result = withDevice(args, command);
  if (result.status !== 0) throw new Error(result.out || ('adb ' + command.join(' ') + ' exited with ' + result.status));
  return result.out;
}

function shellQuote(value) {
  return "'" + String(value).replace(/'/g, "'\\''") + "'";
}

function xmlText(value) {
  return String(value)
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&#10;/g, '\n')
    .replace(/&amp;/g, '&');
}

function parseBounds(value) {
  const match = /\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]/.exec(value || '');
  if (!match) return null;
  const left = Number(match[1]);
  const top = Number(match[2]);
  const right = Number(match[3]);
  const bottom = Number(match[4]);
  return { left, top, right, bottom, x: Math.round((left + right) / 2), y: Math.round((top + bottom) / 2) };
}

// ---- Tools -------------------------------------------------------------------------------------

function statusTool(args) {
  ensureAdb();
  const version = adb(['version'], 30000).out.split('\n')[0];
  const list = devices();
  if (!list.length) {
    return version + '\nNo device connected. Pair and connect in AKN Foundry: Settings → Device testing → ADB Test Device.';
  }
  const lines = [version, ''];
  list.forEach((device) => {
    lines.push('- ' + device.serial + '  ' + device.state + (device.model ? '  (' + device.model + ')' : ''));
    if (device.state === 'device') {
      const pkg = {};
      try {
        const props = deviceText({ serial: device.serial }, ['shell', 'getprop ro.product.model; getprop ro.build.version.release'], 30000);
        const propLines = props.split('\n').map((s) => s.trim()).filter(Boolean);
        if (propLines[0]) pkg.model = propLines[0];
        if (propLines[1]) pkg.android = propLines[1];
      } catch (e) {
        // The model token from `adb devices -l` is usually enough.
      }
      if (pkg.model || pkg.android) {
        lines.push('  ' + [pkg.model, pkg.android ? 'Android ' + pkg.android : ''].filter(Boolean).join(' · '));
      }
    }
  });
  return lines.join('\n');
}

function installTool(args) {
  const apk = path.resolve(process.cwd(), String(args.apk_path || ''));
  if (!fs.existsSync(apk) || !fs.statSync(apk).isFile()) {
    throw new Error('APK not found: ' + apk);
  }
  if (!/\.apk$/i.test(apk)) throw new Error('Not an APK file: ' + apk);
  const grant = args.grant_permissions !== false;
  const flags = ['-s', serial(args), 'install', '-r'];
  if (grant) flags.push('-g');
  flags.push(apk);
  const result = adb(flags, 300000);
  const text = result.out;
  if (result.status !== 0 || /Failure\s*\[/i.test(text) || !/\bSuccess\b/i.test(text)) {
    const failure = /Failure\s*\[[^\]]+\][^\n]*/i.exec(text);
    throw new Error(
      failure
        ? 'Install failed: ' + failure[0]
        : 'Install failed: ' + (text || 'adb exited with ' + result.status),
    );
  }
  const size = (fs.statSync(apk).size / (1024 * 1024)).toFixed(1);
  return 'Installed ' + path.basename(apk) + ' (' + size + ' MB)' + (grant ? ' with all runtime permissions granted.' : '.');
}

function launchTool(args) {
  const pkg = String(args.package_name || '').trim();
  if (!/^[A-Za-z0-9_.]+$/.test(pkg)) throw new Error('Enter a package name like com.example.app.');
  // Clear logcat first so adb_crashes only sees this launch.
  adb(['-s', serial(args), 'logcat', '-c'], 30000);
  if (args.activity) {
    let activity = String(args.activity).trim();
    if (activity.startsWith('.')) activity = pkg + activity;
    const out = deviceText(args, ['shell', 'am', 'start', '-n', pkg + '/' + activity], 60000);
    if (/Error type|does not exist|Unable to find explicit activity/i.test(out)) {
      throw new Error('Could not launch ' + pkg + '/' + activity + ':\n' + out);
    }
    return 'Launched ' + pkg + '/' + activity + '.\n' + out;
  }
  const out = deviceText(args, ['shell', 'monkey', '-p', pkg, '-c', 'android.intent.category.LAUNCHER', '1'], 60000);
  if (/No activities found|monkey aborted|\*\* No activities/i.test(out)) {
    throw new Error('Could not launch ' + pkg + ': monkey found no launcher activity.\n' + out);
  }
  if (!/Events injected:\s*\d+/i.test(out)) {
    throw new Error('Could not launch ' + pkg + ':\n' + out);
  }
  return 'Launched ' + pkg + '.\n' + out;
}

function crashesTool(args) {
  const pkg = String(args.package_name || '').trim();
  if (!/^[A-Za-z0-9_.]+$/.test(pkg)) throw new Error('Enter a package name like com.example.app.');
  const limit = Math.max(10, Math.min(2000, Number(args.lines) || 120));
  const s = serial(args);

  let pid = '';
  try {
    pid = adbText(['-s', s, 'shell', 'pidof', pkg], 30000).split(/\s+/).filter(Boolean)[0] || '';
  } catch (e) {
    // The app may have crashed and already lost its PID.
  }

  // The crash buffer is a set of blocks, each starting at FATAL EXCEPTION. Reading it whole and
  // filtering lines would leak other apps' crashes and split a stack trace; blocks keep it
  // readable and let Process:/PID: decide whether the crash belongs to the requested app.
  const crash = adb(['-s', s, 'logcat', '-d', '-b', 'crash', '-v', 'threadtime', '-t', String(Math.max(limit * 2, 400))], 60000).out;
  if (!pid) {
    const match = new RegExp('Process:\\s*' + pkg.replace(/\./g, '\\.') + '\\s*,\\s*PID:\\s*(\\d+)').exec(crash);
    if (match) pid = match[1];
  }

  const picked = [];
  const seen = new Set();
  const add = (line) => {
    const text = line.replace(/\r$/, '');
    if (!text.trim() || seen.has(text)) return;
    seen.add(text);
    picked.push(text);
  };

  const blocks = [];
  let block = null;
  for (const line of crash.split('\n')) {
    // A Java crash starts at FATAL EXCEPTION; a native one starts with the tombstone banner.
    if (/FATAL EXCEPTION/i.test(line) || /\*\*\* \*\*\* \*\*\*/.test(line)) {
      if (block) blocks.push(block);
      block = [line];
    } else if (block) {
      block.push(line);
    }
  }
  if (block) blocks.push(block);
  for (const lines of blocks) {
    const joined = lines.join('\n');
    const relevant =
      joined.includes('Process: ' + pkg) ||
      joined.includes('Cmdline: ' + pkg) ||
      (pid !== '' && new RegExp('PID:\\s*' + pid + '\\b', 'i').test(joined));
    if (relevant) lines.forEach(add);
  }

  // Error lines from the app's own PID while it is still running.
  if (pid) {
    const appErrors = adb(
      ['-s', s, 'logcat', '-d', '-v', 'threadtime', '--pid=' + pid, '*:E', '-t', String(Math.max(limit * 4, 400))],
      60000,
    ).out;
    appErrors.split('\n').forEach(add);
  }

  // Native DEBUG output and faults tagged with the package or its PID live in the main buffer.
  const full = adb(['-s', s, 'logcat', '-d', '-v', 'threadtime', '-t', String(Math.max(limit * 8, 800))], 60000).out;
  full.split('\n').forEach((line) => {
    const tagged = line.includes(pkg) || (pid !== '' && new RegExp('\\s' + pid + '\\s').test(line));
    if (!tagged) return;
    if (/FATAL EXCEPTION|\bDEBUG\b/.test(line) || /\s[EWF]\s/.test(line)) add(line);
  });

  if (!picked.length) return 'No crashes or fatal errors found for ' + pkg + ' in the recent log.';
  return picked.slice(-limit).join('\n');
}

function uiTreeTool(args) {
  const s = serial(args);
  const remote = '/data/local/tmp/shellforge-window.xml';
  let dump = adb(['-s', s, 'shell', 'uiautomator', 'dump', remote], 60000);
  if (dump.status !== 0 || /ERROR|error/i.test(dump.out) && !/dumped to/i.test(dump.out)) {
    const fallback = '/sdcard/shellforge-window.xml';
    const second = adb(['-s', s, 'shell', 'uiautomator', 'dump', fallback], 60000);
    if (second.status !== 0) {
      throw new Error('Could not read the UI:\n' + (second.out || dump.out));
    }
    dump = second;
  }
  const dumped = /dumped to:\s*(\S+)/i.exec(dump.out);
  const file = dumped ? dumped[1] : remote;
  const xml = adbText(['-s', s, 'exec-out', 'cat', file], 60000);
  if (!xml.includes('<hierarchy')) throw new Error('uiautomator returned no hierarchy. Is the screen on and unlocked?\n' + xml.slice(0, 400));

  const rows = [];
  const nodePattern = /<node\b([^>]*?)\/?>/g;
  let match;
  while ((match = nodePattern.exec(xml)) !== null) {
    const attrs = {};
    const attrPattern = /([\w:-]+)="([^"]*)"/g;
    let attr;
    while ((attr = attrPattern.exec(match[1])) !== null) {
      attrs[attr[1]] = xmlText(attr[2]);
    }
    if (attrs['visible-to-user'] === 'false') continue;
    const text = (attrs.text || '').trim();
    const desc = (attrs['content-desc'] || '').trim();
    const id = (attrs['resource-id'] || '').trim();
    const cls = (attrs.class || '').split('.').pop();
    const bounds = parseBounds(attrs.bounds);
    const interactive = attrs.clickable === 'true' || attrs.focusable === 'true' || attrs.scrollable === 'true' || attrs.checkable === 'true';
    if (!text && !desc && !id && !interactive) continue;
    if (!bounds) continue;
    const flags = [];
    if (attrs.clickable === 'true') flags.push('clickable');
    if (attrs.scrollable === 'true') flags.push('scrollable');
    if (attrs.checkable === 'true') flags.push('checkable');
    if (attrs.enabled === 'false') flags.push('disabled');
    if (attrs.checked === 'true') flags.push('checked');
    rows.push(
      '[' + rows.length + '] ' + (cls || 'View') +
      (text ? ' text=' + JSON.stringify(text) : '') +
      (id ? ' id=' + id : '') +
      (desc ? ' desc=' + JSON.stringify(desc) : '') +
      ' center=(' + bounds.x + ', ' + bounds.y + ')' +
      ' bounds=[' + bounds.left + ',' + bounds.top + '][' + bounds.right + ',' + bounds.bottom + ']' +
      (flags.length ? ' ' + flags.join(' ') : ''),
    );
  }
  if (!rows.length) throw new Error('uiautomator found no visible or interactive elements.');
  const shown = rows.slice(0, 250);
  return shown.join('\n') + (rows.length > shown.length ? '\n… ' + (rows.length - shown.length) + ' more elements not shown.' : '');
}

function screenshotTool(args) {
  const bytes = adbBinary(['-s', serial(args), 'exec-out', 'screencap', '-p'], 120000);
  if (!bytes || bytes.length < 100 || bytes[0] !== 0x89 || bytes[1] !== 0x50) {
    throw new Error('screencap did not return a PNG (the screen may be secure or off).');
  }
  const requested = args.output_path ? String(args.output_path) : '';
  let file;
  if (requested) {
    const resolved = path.resolve(process.cwd(), requested);
    if (fs.existsSync(resolved) && fs.statSync(resolved).isDirectory()) {
      file = path.join(resolved, 'screenshot-' + stamp() + '.png');
    } else if (requested.endsWith('/') || requested.endsWith(path.sep)) {
      file = path.join(resolved, 'screenshot-' + stamp() + '.png');
    } else {
      file = /\.png$/i.test(resolved) ? resolved : resolved + '.png';
    }
  } else {
    file = path.join(TMP, 'screenshot-' + stamp() + '.png');
  }
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, bytes);
  const width = bytes.readUInt32BE(16);
  const height = bytes.readUInt32BE(20);
  const kb = Math.round(bytes.length / 1024);
  return {
    text: 'Screenshot saved to ' + file + ' (' + width + '×' + height + ', ' + kb + ' KB).',
    file,
    image: bytes.toString('base64'),
    mime: 'image/png',
  };
}

function number(value, name) {
  const n = Number(value);
  if (!Number.isFinite(n) || n < -10000 || n > 20000) throw new Error('Give a valid ' + name + ' coordinate.');
  return Math.round(n);
}

function interactTool(args) {
  const action = String(args.action || '').toLowerCase();
  const s = serial(args);
  const run = (command) => {
    const out = adbText(['-s', s, 'shell'].concat(command), 60000);
    return out;
  };
  switch (action) {
    case 'tap': {
      const x = number(args.x, 'x');
      const y = number(args.y, 'y');
      run(['input', 'tap', String(x), String(y)]);
      return 'Tapped (' + x + ', ' + y + ').';
    }
    case 'swipe': {
      const x = number(args.x, 'x');
      const y = number(args.y, 'y');
      const x2 = number(args.x2, 'x2');
      const y2 = number(args.y2, 'y2');
      const duration = Math.max(50, Math.min(5000, Number(args.duration) || 300));
      run(['input', 'swipe', String(x), String(y), String(x2), String(y2), String(duration)]);
      return 'Swiped (' + x + ', ' + y + ') → (' + x2 + ', ' + y2 + ') over ' + duration + ' ms.';
    }
    case 'text': {
      const value = String(args.text || '');
      if (!value) throw new Error('Give the text to type.');
      // `input text` uses %s for a space. Single-quote it for the device shell.
      run(['input', 'text', shellQuote(value.replace(/ /g, '%s'))]);
      return 'Typed ' + JSON.stringify(value) + '.';
    }
    case 'back':
      run(['input', 'keyevent', '4']);
      return 'Pressed Back.';
    case 'home':
      run(['input', 'keyevent', '3']);
      return 'Pressed Home.';
    case 'enter':
      run(['input', 'keyevent', '66']);
      return 'Pressed Enter.';
    case 'keyevent': {
      const key = String(args.keyevent || args.key || '').trim();
      if (!key) throw new Error('Give a keyevent name or number.');
      run(['input', 'keyevent', key]);
      return 'Sent keyevent ' + key + '.';
    }
    default:
      throw new Error('Use action tap, swipe, text, back, home, enter, or keyevent.');
  }
}

function appDataTool(args) {
  const pkg = String(args.package_name || '').trim();
  if (!/^[A-Za-z0-9_.]+$/.test(pkg)) throw new Error('Enter a package name like com.example.app.');
  const command = String(args.command || 'ls -la');
  const s = serial(args);
  const result = adb(['-s', s, 'shell', 'run-as ' + pkg + ' sh -c ' + shellQuote(command)], 60000);
  const out = result.out;
  if (result.status !== 0 || /not debuggable|unknown package|run-as:/i.test(out)) {
    throw new Error('Could not read app data for ' + pkg + '. adb_app_data only works on debuggable (debug) builds.\n' + out);
  }
  return '$ ' + command + '\n' + (out || '(no output)');
}

function stamp() {
  const d = new Date();
  const pad = (n) => String(n).padStart(2, '0');
  return d.getFullYear() + pad(d.getMonth() + 1) + pad(d.getDate()) + '-' + pad(d.getHours()) + pad(d.getMinutes()) + pad(d.getSeconds());
}

// ---- MCP server --------------------------------------------------------------------------------

const SERIAL_PROP = { type: 'string', description: 'Device serial. Defaults to the only connected device.' };
const TOOLS = [
  {
    name: 'adb_status',
    run: statusTool,
    description: 'Show the connected Android devices, model and Android version. Pair and connect first in AKN Foundry Settings → Device testing → ADB Test Device.',
    props: {},
  },
  {
    name: 'adb_install',
    run: installTool,
    description: 'Install or update an APK with adb install -r, optionally granting all runtime permissions (-g). Returns the exact failure reason (INSTALL_FAILED_…) when it fails.',
    props: {
      apk_path: { type: 'string', description: 'APK path, absolute or relative to the project.' },
      grant_permissions: { type: 'boolean', description: 'Grant all runtime permissions during install. Default true.' },
      serial: SERIAL_PROP,
    },
    required: ['apk_path'],
  },
  {
    name: 'adb_launch',
    run: launchTool,
    description: 'Clear logcat and launch an app: its launcher activity with monkey, or an explicit activity. Use before adb_crashes to see what this launch logged.',
    props: {
      package_name: { type: 'string', description: 'Package name, e.g. com.example.app.' },
      activity: { type: 'string', description: 'Optional activity, e.g. .MainActivity or com.example.app.MainActivity.' },
      serial: SERIAL_PROP,
    },
    required: ['package_name'],
  },
  {
    name: 'adb_crashes',
    run: crashesTool,
    description: 'Read recent crashes and fatal errors for an app: AndroidRuntime FATAL EXCEPTION, native DEBUG lines, crash-buffer entries and that app PID’s error logs.',
    props: {
      package_name: { type: 'string', description: 'Package name, e.g. com.example.app.' },
      lines: { type: 'number', description: 'How many matching lines to return. Default 120.' },
      serial: SERIAL_PROP,
    },
    required: ['package_name'],
  },
  {
    name: 'adb_ui_tree',
    run: uiTreeTool,
    description: 'Dump the current screen with uiautomator and return the pruned visible/interactive elements: text, resource id, content description, center (x, y), bounds and flags. Use the center with adb_interact tap.',
    props: { serial: SERIAL_PROP },
  },
  {
    name: 'adb_screenshot',
    run: screenshotTool,
    description: 'Capture the device screen as a compressed PNG and save it in the project’s .shellforge/adb folder (or output_path). Returns the path and the image.',
    props: {
      output_path: { type: 'string', description: 'Optional file or folder. Relative paths are resolved against the project.' },
      serial: SERIAL_PROP,
    },
  },
  {
    name: 'adb_interact',
    run: interactTool,
    description: 'Drive the UI: tap, swipe, type text, Back, Home, Enter, or a raw keyevent. Coordinates come from adb_ui_tree.',
    props: {
      action: { type: 'string', enum: ['tap', 'swipe', 'text', 'back', 'home', 'enter', 'keyevent'] },
      x: { type: 'number' },
      y: { type: 'number' },
      x2: { type: 'number' },
      y2: { type: 'number' },
      duration: { type: 'number', description: 'Swipe duration in milliseconds, default 300.' },
      text: { type: 'string' },
      keyevent: { type: 'string', description: 'Android key name or number, e.g. KEYCODE_TAB or 61.' },
      serial: SERIAL_PROP,
    },
    required: ['action'],
  },
  {
    name: 'adb_app_data',
    run: appDataTool,
    description: 'Run a shell command as a debuggable app with run-as, e.g. list files, read SharedPreferences, inspect a database. Only works for debug builds.',
    props: {
      package_name: { type: 'string' },
      command: { type: 'string', description: 'Shell command, default ls -la.' },
      serial: SERIAL_PROP,
    },
    required: ['package_name'],
  },
];

function runTool(name, args) {
  const tool = TOOLS.find((t) => t.name === name);
  if (!tool) throw new Error('Unknown tool ' + name);
  return tool.run(args || {});
}

function mcp() {
  const send = (msg) => process.stdout.write(JSON.stringify(msg) + '\n');
  const rl = require('readline').createInterface({ input: process.stdin });
  rl.on('line', async (line) => {
    if (!line.trim()) return;
    let msg;
    try {
      msg = JSON.parse(line);
    } catch (e) {
      return;
    }
    const { id, method, params } = msg;
    if (id === undefined) return; // notifications
    try {
      if (method === 'initialize') {
        send({
          jsonrpc: '2.0',
          id,
          result: {
            protocolVersion: (params && params.protocolVersion) || '2025-06-18',
            capabilities: { tools: {} },
            serverInfo: { name: 'shellforge-adb', version: VERSION },
            instructions: 'Use these tools to test an Android app on a real phone or emulator. Start with adb_status, install with adb_install, launch with adb_launch, then read adb_crashes and adb_ui_tree. Drive the UI with adb_interact and look with adb_screenshot.',
          },
        });
      } else if (method === 'ping') {
        send({ jsonrpc: '2.0', id, result: {} });
      } else if (method === 'tools/list') {
        send({
          jsonrpc: '2.0',
          id,
          result: {
            tools: TOOLS.map((t) => ({
              name: t.name,
              description: t.description,
              inputSchema: { type: 'object', properties: t.props, required: t.required || [] },
            })),
          },
        });
      } else if (method === 'tools/call') {
        const res = await runTool(params.name, params.arguments);
        const content = [];
        if (typeof res === 'string') {
          content.push({ type: 'text', text: res });
        } else if (res) {
          if (res.text) content.push({ type: 'text', text: res.text });
          if (res.image) content.push({ type: 'image', data: res.image, mimeType: res.mime || 'image/png' });
        }
        if (!content.length) content.push({ type: 'text', text: 'Done.' });
        send({ jsonrpc: '2.0', id, result: { content, isError: false } });
      } else {
        send({ jsonrpc: '2.0', id, error: { code: -32601, message: 'Method not found: ' + method } });
      }
    } catch (e) {
      if (method === 'tools/call') {
        send({ jsonrpc: '2.0', id, result: { content: [{ type: 'text', text: e.message }], isError: true } });
      } else {
        send({ jsonrpc: '2.0', id, error: { code: -32603, message: e.message } });
      }
    }
  });
}

// ---- Command line ------------------------------------------------------------------------------

const HELP = `shellforge-adb: inspect and drive an Android test device.

  status                        connected devices, model and Android version
  install <apk> [--no-grant]    install/update an APK (grants runtime permissions by default)
  launch <package> [activity]   clear logcat and launch the app
  crashes <package> [--lines N] recent crashes and fatal errors (default 120 lines)
  ui                            pruned visible/interactive elements with tap coordinates
  screenshot [file|folder]      PNG screenshot; default ./.shellforge/adb/
  tap <x> <y>                   tap a point from "ui"
  swipe <x> <y> <x2> <y2> [ms]  swipe with a real touch
  text <text>                   type into the focused field
  back | home | enter           press a navigation key
  keyevent <name|number>        any Android keyevent
  app-data <package> [command]  run a command as a debug app (run-as)
  mcp                           run as an MCP server on stdio

Pair and connect first in AKN Foundry: Settings → Device testing → ADB Test Device.`;

function cli(argv) {
  const [cmd, ...rest] = argv;
  const flag = (name) => {
    const i = rest.indexOf(name);
    if (i >= 0) {
      rest.splice(i, 1);
      return true;
    }
    return false;
  };
  const option = (name) => {
    const i = rest.indexOf(name);
    if (i >= 0) {
      const value = rest[i + 1];
      rest.splice(i, 2);
      return value;
    }
    return undefined;
  };
  let result;
  switch (cmd) {
    case undefined:
    case 'help':
    case '-h':
    case '--help':
      console.log(HELP);
      return 0;
    case 'mcp':
      mcp();
      return null;
    case 'status':
      result = statusTool({});
      break;
    case 'install':
      result = installTool({ apk_path: rest[0], grant_permissions: !flag('--no-grant') });
      break;
    case 'launch':
      result = launchTool({ package_name: rest[0], activity: rest[1] });
      break;
    case 'crashes': {
      const lines = option('--lines');
      result = crashesTool({ package_name: rest[0], lines: lines ? Number(lines) : 120 });
      break;
    }
    case 'ui':
      result = uiTreeTool({});
      break;
    case 'screenshot': {
      const out = screenshotTool({ output_path: rest[0] });
      console.log(out.text);
      return 0;
    }
    case 'tap':
      result = interactTool({ action: 'tap', x: Number(rest[0]), y: Number(rest[1]) });
      break;
    case 'swipe': {
      const duration = rest[4] ? Number(rest[4]) : 300;
      result = interactTool({
        action: 'swipe',
        x: Number(rest[0]),
        y: Number(rest[1]),
        x2: Number(rest[2]),
        y2: Number(rest[3]),
        duration,
      });
      break;
    }
    case 'text':
      result = interactTool({ action: 'text', text: rest.join(' ') });
      break;
    case 'back':
    case 'home':
    case 'enter':
      result = interactTool({ action: cmd });
      break;
    case 'keyevent':
      result = interactTool({ action: 'keyevent', keyevent: rest.join(' ') });
      break;
    case 'app-data': {
      const command = option('--command');
      result = appDataTool({ package_name: rest[0], command: command || rest.slice(1).join(' ') || 'ls -la' });
      break;
    }
    default:
      console.error('Unknown command: ' + cmd + '\n\n' + HELP);
      return 2;
  }
  console.log(result);
  return 0;
}

Promise.resolve()
  .then(() => cli(process.argv.slice(2)))
  .then((code) => {
    if (code !== null && code !== undefined) process.exitCode = code;
  })
  .catch((e) => {
    console.error(e.message);
    process.exitCode = 1;
  });
