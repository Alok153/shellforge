#!/opt/node/bin/node
// shellforge-sandbox: install, run and inspect an APK in AKN Foundry's two isolated slots.
//
//   shellforge-sandbox status
//   shellforge-sandbox install ./app-debug.apk
//   shellforge-sandbox run ./app-debug.apk [p0|p1] [--force]
//   shellforge-sandbox run com.example.app [p0|p1] [--force]
//   shellforge-sandbox stop com.example.app | all | p0 | p1
//   shellforge-sandbox crash-log com.example.app [--limit 40]
//   shellforge-sandbox screenshot [file.png]        (active slot)
//   shellforge-sandbox screenshot com.example.app [file.png]
//   shellforge-sandbox input com.example.app tap 540 1200
//   shellforge-sandbox input com.example.app text "hello"
//   shellforge-sandbox mcp              (an MCP server on stdio, for agents)
//
// The actual slots live in the AKN Foundry app. This command talks to its loopback bridge; the
// port and key are written to ~/.shellforge/sandbox/bridge.json when the app is running.
// The app bundles an ARM64 libshellforge_sandbox.so runtime. On a device whose ABI cannot load
// it (for example x86_64), run/stop/crash logs still work, and the Kotlin/Java guest window can
// still be hosted; a guest that needs its own ARM64 JNI libraries logs that load failure instead
// of running that code.
'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');

const VERSION = '1';
const HOME = os.homedir() || '/root';
const CONFIG = path.join(HOME, '.shellforge', 'sandbox', 'bridge.json');
const OUTPUT_DIR = path.join(process.cwd(), '.shellforge', 'sandbox');

function readConfig() {
  let raw;
  try {
    raw = fs.readFileSync(CONFIG, 'utf8');
  } catch (e) {
    throw new Error(
      'AKN Foundry\'s sandbox bridge is not running. Open AKN Foundry and wait for the Linux ' +
        'environment to be ready, then retry. (Looked for ' + CONFIG + ')',
    );
  }
  let cfg;
  try {
    cfg = JSON.parse(raw);
  } catch (e) {
    throw new Error('The sandbox bridge file is corrupt: ' + CONFIG);
  }
  if (!cfg.port || !cfg.token) throw new Error('The sandbox bridge file is incomplete: ' + CONFIG);
  return cfg;
}

function rpc(action, args) {
  const cfg = readConfig();
  const body = JSON.stringify({ token: cfg.token, action, args: args || {} });
  return new Promise((resolve, reject) => {
    const req = http.request(
      {
        host: '127.0.0.1',
        port: cfg.port,
        path: '/',
        method: 'POST',
        timeout: 15000,
        headers: {
          'Content-Type': 'application/json',
          'Content-Length': Buffer.byteLength(body),
        },
      },
      (res) => {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => {
          const text = Buffer.concat(chunks).toString('utf8');
          let data;
          try {
            data = JSON.parse(text);
          } catch (e) {
            reject(new Error('The sandbox bridge returned invalid JSON: ' + text.slice(0, 200)));
            return;
          }
          if (!data.ok) reject(new Error(data.error || 'The sandbox bridge refused the request'));
          else resolve(data);
        });
      },
    );
    req.on('timeout', () => req.destroy(new Error('The sandbox bridge timed out')));
    req.on('error', (e) => reject(new Error('Could not reach the sandbox bridge: ' + e.message)));
    req.write(body);
    req.end();
  });
}

function stateSummary(state) {
  if (!state) return '';
  const out = [];
  if (state.apk) {
    out.push(
      'APK: ' + state.apk.label + ' (' + state.apk.package + ', ' +
        (state.apk.version || 'version unknown') + ', minSdk ' + (state.apk.min_sdk || '?') + ')',
    );
  } else {
    out.push('APK: none installed');
  }
  const slots = state.slots || [];
  if (!slots.length) out.push('Slots: idle');
  else {
    for (const s of slots) {
      out.push(
        'Slot ' + s.label + ': ' + s.package + ' — ' + s.hooks +
          ' · ' + (s.window_attached ? 'guest window attached' : 'guest window not attached'),
      );
      if (s.last_event) out.push('  Last event: ' + s.last_event);
    }
    if (state.active_slot) {
      out.push('Active slot: ' + state.active_slot + ' · ' + (state.active_package || 'unknown'));
    }
  }
  const ram = Number(state.total_ram || 0);
  if (ram > 0) {
    out.push('RAM: ' + (ram / (1024 * 1024 * 1024)).toFixed(1) + ' GB' + (state.low_ram ? ' (low-memory warning active)' : ''));
  }
  return out.join('\n');
}

async function status() {
  const data = await rpc('status', {});
  return 'Sandbox bridge: ready\n' + stateSummary(data.state);
}

async function install(apkPath) {
  if (!apkPath) throw new Error('Usage: shellforge-sandbox install <apk>');
  const resolved = path.resolve(apkPath);
  if (!fs.existsSync(resolved)) throw new Error('APK not found: ' + apkPath);
  const data = await rpc('install', { path: resolved });
  return (
    'Installed ' + data.label + ' (' + data.package + ', ' + (data.version || 'version unknown') + ')\n' +
    'Copied into AKN Foundry\'s private cache; not installed into Android.\n' +
    stateSummary(data.state)
  );
}

async function run(target, opts) {
  if (!target) {
    throw new Error('Usage: shellforge-sandbox run <apk_path_or_package> [p0|p1] [--force]');
  }
  let packageName = target;
  let staged = '';
  const resolved = path.resolve(target);
  if (fs.existsSync(resolved) && fs.statSync(resolved).isFile()) {
    const installed = await rpc('install', { path: resolved });
    packageName = installed.package;
    staged =
      'Staged ' + installed.label + ' (' + installed.package + ', ' +
      (installed.version || 'version unknown') + ') from ' + resolved + '\n';
  }
  const args = { package: packageName };
  if (opts && opts.slot) args.slot = opts.slot;
  if (opts && opts.force) args.force = true;
  const data = await rpc('run', args);
  return (
    staged + 'Started ' + data.package + ' in slot ' + data.label + '.\n' +
    stateSummary(data.state)
  );
}

async function stop(target) {
  if (!target) throw new Error('Usage: shellforge-sandbox stop <package|all|p0|p1>');
  if (target === 'all') {
    const data = await rpc('status', {});
    const slots = (data.state && data.state.slots) || [];
    const stopped = [];
    for (const slot of slots) {
      const res = await rpc('stop', { package: slot.package });
      stopped.push(...(res.stopped || []));
    }
    return stopped.length ? 'Stopped: ' + stopped.join(', ') : 'No slots were running.';
  }
  const data = await rpc('stop', { package: target });
  return data.stopped && data.stopped.length
    ? 'Stopped: ' + data.stopped.join(', ')
    : 'Nothing matched ' + target + '.';
}

async function crashLog(packageName, limit) {
  if (!packageName) throw new Error('Usage: shellforge-sandbox crash-log <package> [--limit N]');
  const data = await rpc('crash_log', { package: packageName, limit: limit || 40 });
  const lines = data.lines || [];
  return (
    'Sandbox events for ' + packageName + '\n' +
    'Guest log: ' + data.guest_log + '\n' +
    (lines.length ? lines.join('\n') : 'No events yet. Run the app first.')
  );
}

async function activePackage() {
  const data = await rpc('status', {});
  return (data.state && data.state.active_package) || '';
}

async function screenshot(packageName, outputPath) {
  let pkg = packageName || '';
  let target = outputPath;
  // Forms: `screenshot [file.png]` targets the active slot; `screenshot <package> [file.png]`
  // keeps the old two-argument form. A .png or a path cannot be a package name.
  if (pkg && (pkg.toLowerCase().endsWith('.png') || pkg.includes('/') || pkg.startsWith('.'))) {
    target = pkg;
    pkg = '';
  }
  if (!pkg) pkg = await activePackage();
  if (!pkg) {
    throw new Error('No sandbox slot is running; launch one first or pass a package name.');
  }
  const data = await rpc('screenshot', { package: pkg });
  if (!target) {
    fs.mkdirSync(OUTPUT_DIR, { recursive: true });
    const stamp = new Date().toISOString().replace(/[:.]/g, '-');
    target = path.join(OUTPUT_DIR, pkg + '-' + stamp + '.png');
  } else {
    target = path.resolve(target);
    if (fs.existsSync(target) && fs.statSync(target).isDirectory()) {
      const stamp = new Date().toISOString().replace(/[:.]/g, '-');
      target = path.join(target, pkg + '-' + stamp + '.png');
    } else {
      fs.mkdirSync(path.dirname(target), { recursive: true });
    }
  }
  fs.writeFileSync(target, Buffer.from(data.png_base64, 'base64'));
  const note = data.snapshot ? '\nSandbox gallery copy: ' + data.snapshot : '';
  return {
    text: 'Screenshot of ' + pkg + ' saved to ' + target + note,
    image: data.png_base64,
    mime: 'image/png',
  };
}

async function input(packageName, action, values) {
  if (!packageName || !action) {
    throw new Error('Usage: shellforge-sandbox input <package> <tap|swipe|text|back|home|enter|keyevent> ...');
  }
  const args = Object.assign({}, values || {});
  if (action === 'tap') args.x = Number(args.x);
  if (action === 'swipe') {
    args.x = Number(args.x);
    args.y = Number(args.y);
    args.x2 = Number(args.x2);
    args.y2 = Number(args.y2);
    args.duration = args.duration === undefined ? 300 : Number(args.duration);
  }
  const data = await rpc('input', {
    package: packageName,
    input: action,
    input_args: args,
  });
  return 'Input ' + action + ' accepted by ' + packageName + '.\n' + (data.result || '');
}

// ---- MCP tools ---------------------------------------------------------------------------------

const TOOLS = [
  {
    name: 'sandbox_install',
    run: (args) => install(args.apk_path),
    description: 'Install an APK into AKN Foundry\'s private sandbox cache (never into Android) and read its package, label and minSdk. Stop running slots first.',
    props: {
      apk_path: { type: 'string', description: 'Path inside the Linux environment, for example /root/projects/MyApp/app-debug.apk.' },
    },
    required: ['apk_path'],
  },
  {
    name: 'sandbox_run',
    run: (args) => run(args.package_name || args.apk_path, { slot: args.slot, force: args.force }),
    description: 'Start an APK in an isolated slot process. Accepts an APK path (staged first) or a package already installed in the sandbox. Returns the slot, state, window-attached flag and hook mode. On a device below 8 GB pass force=true after warning the user.',
    props: {
      package_name: { type: 'string', description: 'Installed sandbox package, for example com.example.app.' },
      apk_path: { type: 'string', description: 'Alternative to package_name: path inside the Linux environment; staged and launched directly.' },
      slot: { type: 'string', enum: ['p0', 'p1'], description: 'Optional slot; the first free one by default.' },
      force: { type: 'boolean', description: 'Launch despite the low-memory warning.' },
    },
    required: [],
  },
  {
    name: 'sandbox_stop',
    run: (args) => stop(args.package_name || args.target),
    description: 'Stop a package, a slot (p0/p1) or every slot. The slot process is killed and its resources are released.',
    props: {
      package_name: { type: 'string', description: 'Package name, p0, p1 or all.' },
      target: { type: 'string', description: 'Alias for package_name.' },
    },
    required: [],
  },
  {
    name: 'sandbox_crash_log',
    run: (args) => crashLog(args.package_name, args.limit),
    description: 'Read the durable sandbox event log for a package: start/stop, hook fallback reasons, guest stderr and uncaught exceptions. Lines are also in ~/.shellforge/crashes/sandbox/events.jsonl.',
    props: {
      package_name: { type: 'string' },
      limit: { type: 'number', description: 'Maximum lines, default 40.' },
    },
    required: ['package_name'],
  },
  {
    name: 'sandbox_screenshot',
    run: (args) => screenshot(args.package_name, args.output_path),
    description: 'Capture the live guest window as a PNG. With no package_name it targets the active slot. Defaults to ./.shellforge/sandbox/ and always keeps a copy in ~/.shellforge/crashes/sandbox/snapshots/. Uses PixelCopy on the hosted guest window, with a decor-view draw fallback.',
    props: {
      package_name: { type: 'string', description: 'Optional; defaults to the active slot.' },
      output_path: { type: 'string', description: 'Optional file or folder. Defaults to ./.shellforge/sandbox/.' },
    },
    required: [],
  },
  {
    name: 'sandbox_input',
    run: (args) =>
      input(args.package_name, args.action, {
        x: args.x,
        y: args.y,
        x2: args.x2,
        y2: args.y2,
        duration: args.duration,
        text: args.text,
        keyevent: args.keyevent,
      }),
    description: 'Drive the hosted guest window: tap, swipe, type text, Back, Home, Enter or a raw keyevent. Dispatches real MotionEvent/KeyEvent objects on the slot UI thread.',
    props: {
      package_name: { type: 'string' },
      action: { type: 'string', enum: ['tap', 'swipe', 'text', 'back', 'home', 'enter', 'keyevent'] },
      x: { type: 'number' },
      y: { type: 'number' },
      x2: { type: 'number' },
      y2: { type: 'number' },
      duration: { type: 'number', description: 'Swipe duration in milliseconds, default 300.' },
      text: { type: 'string' },
      keyevent: { type: 'string', description: 'Android key name or number, e.g. KEYCODE_TAB or 61.' },
    },
    required: ['package_name', 'action'],
  },
  {
    name: 'sandbox_status',
    run: () => status(),
    description: 'Show the installed APK, active slot, running slots, guest-window attachment, last event/crash summary and device memory.',
    props: {},
    required: [],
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
            serverInfo: { name: 'shellforge-sandbox', version: VERSION },
            instructions:
              'Use these tools to run an APK in AKN Foundry\'s two isolated slot processes. ' +
              'sandbox_run accepts an APK path or package, sandbox_status reports the active slot ' +
              'and whether the guest window is attached, and sandbox_screenshot/sandbox_input ' +
              'drive that window. A slot keeps running until you call sandbox_stop (or the user ' +
              'taps Stop in its notification).',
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

const HELP = `shellforge-sandbox: install and preview an APK in two isolated AKN Foundry processes.

  status                          APK, active slot, window attachment, last event and RAM
  install <apk>                   copy an APK into the private sandbox cache
  run <apk|package> [p0|p1] [--slot p0|p1] [--force]
                                  stage an APK (when a path is given) and start a slot
  stop <package|all|p0|p1>        kill the slot process immediately
  crash-log <package> [--limit N] start/stop, hook fallback and guest crash events
  screenshot [file.png]           capture the active slot; also kept in the sandbox gallery
  screenshot <package> [file.png] capture a specific guest
  input <package> tap <x> <y>     drive the live guest window
  input <package> swipe <x> <y> <x2> <y2> [ms]
  input <package> text "<text>" | back | home | enter | keyevent <key>
  mcp                             run as an MCP server on stdio

Start AKN Foundry once so the bridge is running. Slots stay alive in a foreground notification
until stopped. The sandbox is experimental; see Settings → APK Sandbox and docs/SANDBOX.md.`;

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
      result = status();
      break;
    case 'install':
      result = install(rest[0]);
      break;
    case 'run': {
      const force = flag('--force');
      const slot = option('--slot') || rest[1];
      result = run(rest[0], { slot, force });
      break;
    }
    case 'stop':
      result = stop(rest[0]);
      break;
    case 'crash-log': {
      const limit = option('--limit');
      result = crashLog(rest[0], limit ? Number(limit) : 40);
      break;
    }
    case 'screenshot': {
      result = screenshot(rest[0], rest[1]);
      break;
    }
    case 'input': {
      const action = rest[1];
      const values = {};
      if (action === 'tap') {
        values.x = Number(rest[2]);
        values.y = Number(rest[3]);
      } else if (action === 'swipe') {
        values.x = Number(rest[2]);
        values.y = Number(rest[3]);
        values.x2 = Number(rest[4]);
        values.y2 = Number(rest[5]);
        values.duration = rest[6] ? Number(rest[6]) : 300;
      } else if (action === 'text') {
        values.text = rest.slice(2).join(' ');
      } else if (action === 'keyevent') {
        values.keyevent = rest.slice(2).join(' ');
      }
      result = input(rest[0], action, values);
      break;
    }
    default:
      console.error('Unknown command: ' + cmd + '\n\n' + HELP);
      return 2;
  }
  return Promise.resolve(result).then((value) => {
    if (value && typeof value === 'object' && value.text) console.log(value.text);
    else console.log(value);
    return 0;
  });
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
