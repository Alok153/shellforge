#!/opt/node/bin/node
// shellforge-android-test: zero-ADB Android testing for coding agents.
//
//   shellforge-android-test init [project]
//   shellforge-android-test run [project] [--filter <pattern>]
//   shellforge-android-test screenshots [project] [--limit N]
//   shellforge-android-test crashes [package] [--limit N]
//   shellforge-android-test enable-bridge | disable-bridge | bridge-status
//   shellforge-android-test mcp              (an MCP server on stdio, for agents)
//
// Layer 1 renders screens with Robolectric + Roborazzi on the phone's own CPU, so no emulator or
// ADB is needed. Layer 2 collects crashes from real debug APKs through AKN Foundry's debug-only
// Gradle bridge. Installed by AKN Foundry; changes here are overwritten.
'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawnSync } = require('child_process');

const VERSION = '1';
const HOME = os.homedir() || '/root';
const ROBO_TMP = path.join(HOME, '.cache', 'robo-tmp');
const CRASH_ROOT = path.join(HOME, '.shellforge', 'crashes');
const BRIDGE_SCRIPT = path.join(HOME, '.shellforge', 'init.d', 'shellforge-crash-bridge.gradle');
const BRIDGE_TEMPLATE = '/opt/shellforge/shellforge-crash-bridge.gradle';
const GRADLE_INIT_DIR = path.join(HOME, '.gradle', 'init.d');
const GRADLE_INIT_LINK = path.join(GRADLE_INIT_DIR, 'shellforge-crash-bridge.gradle');
const BRIDGE_MARKER = 'ShellForge zero-ADB crash bridge';
const ANDROID_TEST_MARKER = 'ShellForge android-test';
const ROBOLECTRIC_VERSION = '4.18.1';
const ROBORAZZI_VERSION = '1.81.0';
// 1.8.0 exists only as alphas; ext:junit 1.3.0 itself depends on the stable 1.7.0.
const ANDROIDX_TEST_CORE = '1.7.0';
const ANDROIDX_TEST_JUNIT = '1.3.0';
const FALLBACK_COMPOSE_VERSION = '1.10.3';

// ---- Small helpers -----------------------------------------------------------------------------

function readIf(file) {
  try {
    return fs.readFileSync(file, 'utf8');
  } catch (e) {
    return '';
  }
}

function writeIfChanged(file, content, mode) {
  if (readIf(file) === content) {
    if (mode !== undefined) {
      try { fs.chmodSync(file, mode); } catch (e) { /* ignore */ }
    }
    return false;
  }
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, content, { encoding: 'utf8', mode: mode === undefined ? 0o644 : mode });
  if (mode !== undefined) {
    try { fs.chmodSync(file, mode); } catch (e) { /* ignore */ }
  }
  return true;
}

function trimText(value, max) {
  const text = String(value || '').trim();
  return text.length > max ? text.slice(0, max) + '\n...' : text;
}

function shellQuote(value) {
  return "'" + String(value).replace(/'/g, "'\\''") + "'";
}

function unique(values) {
  return Array.from(new Set(values));
}

function isFile(file) {
  try { return fs.statSync(file).isFile(); } catch (e) { return false; }
}

function isDir(file) {
  try { return fs.statSync(file).isDirectory(); } catch (e) { return false; }
}

function rel(root, file) {
  return path.relative(root, file).split(path.sep).join('/');
}

function formatTime(ms) {
  const date = new Date(Number(ms) || Date.now());
  const pad = (n) => String(n).padStart(2, '0');
  return date.getFullYear() + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate()) +
    ' ' + pad(date.getHours()) + ':' + pad(date.getMinutes()) + ':' + pad(date.getSeconds());
}

function humanSize(bytes) {
  const n = Number(bytes) || 0;
  if (n < 1024) return n + ' B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
  return (n / (1024 * 1024)).toFixed(1) + ' MB';
}

// ---- Android project discovery -----------------------------------------------------------------

function hasBuildFile(dir) {
  return isFile(path.join(dir, 'build.gradle.kts')) || isFile(path.join(dir, 'build.gradle'));
}

function buildFileOf(dir) {
  const kts = path.join(dir, 'build.gradle.kts');
  if (isFile(kts)) return kts;
  const groovy = path.join(dir, 'build.gradle');
  if (isFile(groovy)) return groovy;
  return null;
}

function findGradleRoot(input) {
  let dir = path.resolve(input || process.cwd());
  if (!isDir(dir)) throw new Error('Project folder not found: ' + dir);
  const start = dir;
  for (;;) {
    if (isFile(path.join(dir, 'settings.gradle.kts')) || isFile(path.join(dir, 'settings.gradle'))) return dir;
    const parent = path.dirname(dir);
    if (parent === dir) break;
    dir = parent;
  }
  if (hasBuildFile(start)) return start;
  throw new Error('No Gradle project found at ' + start + '. Pass an Android project folder.');
}

function moduleDirectories(root) {
  const settings = readIf(path.join(root, 'settings.gradle.kts')) + '\n' + readIf(path.join(root, 'settings.gradle'));
  const includes = [];
  settings.split('\n').forEach((line) => {
    if (!/\binclude\b/.test(line)) return;
    const quoted = line.match(/["'](:[^"']+)["']/g) || [];
    quoted.forEach((raw) => includes.push(raw.slice(1, -1)));
  });

  const candidates = [];
  if (includes.length) {
    includes.forEach((gradlePath) => {
      const relative = gradlePath.replace(/^:/, '').split(':').filter(Boolean).join(path.sep);
      candidates.push({ gradlePath: gradlePath, dir: path.join(root, relative) });
    });
  } else {
    if (hasBuildFile(root)) candidates.push({ gradlePath: '', dir: root });
    let entries = [];
    try { entries = fs.readdirSync(root, { withFileTypes: true }); } catch (e) { entries = []; }
    entries.filter((entry) => entry.isDirectory() && !entry.name.startsWith('.') && entry.name !== 'build')
      .sort((a, b) => a.name.localeCompare(b.name))
      .forEach((entry) => {
        const dir = path.join(root, entry.name);
        if (hasBuildFile(dir)) candidates.push({ gradlePath: ':' + entry.name, dir: dir });
      });
  }

  return candidates
    .filter((candidate) => hasBuildFile(candidate.dir))
    .map((candidate) => {
      const buildFile = buildFileOf(candidate.dir);
      const content = readIf(buildFile);
      return {
        gradlePath: candidate.gradlePath,
        dir: candidate.dir,
        buildFile: buildFile,
        content: content,
        isApp: /com\.android\.application/.test(content),
        isLibrary: /com\.android\.library/.test(content),
        isKts: buildFile.endsWith('.kts'),
      };
    });
}

function firstMatch(text, regex) {
  const match = regex.exec(text || '');
  return match && match[1] ? match[1].trim() : '';
}

function resolveClassName(name, packageName) {
  if (!name) return '';
  let clean = String(name).trim();
  if (!clean || clean.startsWith('@')) return '';
  if (clean.includes('${applicationId}')) clean = clean.replace(/\$\{applicationId\}/g, packageName || '');
  if (clean.startsWith('.')) return (packageName || '') + clean;
  if (!clean.includes('.')) return (packageName ? packageName + '.' : '') + clean;
  return clean;
}

function findLauncherActivity(manifest, packageName) {
  const activities = [];
  const regex = /<(activity|activity-alias)\b([^>]*)>([\s\S]*?)<\/\1>/g;
  let match;
  while ((match = regex.exec(manifest || '')) !== null) {
    const attrs = match[2] || '';
    const body = match[3] || '';
    const name = firstMatch(attrs, /\bandroid:name\s*=\s*["']([^"']+)["']/);
    if (!name) continue;
    const target = firstMatch(attrs, /\bandroid:targetActivity\s*=\s*["']([^"']+)["']/);
    const launcher = body.includes('android.intent.action.MAIN') && body.includes('android.intent.category.LAUNCHER');
    activities.push({ name: target || name, launcher: launcher });
  }
  const chosen = activities.find((activity) => activity.launcher) || activities[0];
  return chosen ? resolveClassName(chosen.name, packageName) : '';
}

function detectComposeVersion(content) {
  const match = content.match(/androidx\.compose\.(?:ui|foundation|material3|runtime):[A-Za-z0-9_.-]+:([^"'\s)]+)/);
  return match && match[1] ? match[1] : FALLBACK_COMPOSE_VERSION;
}

function analyze(project) {
  const module = project.module;
  const content = module.content;
  const manifestFile = path.join(module.dir, 'src', 'main', 'AndroidManifest.xml');
  const manifest = readIf(manifestFile);
  const namespace = firstMatch(content, /\bnamespace\s*=\s*["']([^"']+)["']/) ||
    firstMatch(content, /\bnamespace\s+["']([^"']+)["']/);
  const applicationId = firstMatch(content, /\bapplicationId\s*=\s*["']([^"']+)["']/) ||
    firstMatch(content, /\bapplicationId\s+["']([^"']+)["']/);
  const manifestPackage = firstMatch(manifest, /<manifest\b[^>]*\bpackage\s*=\s*["']([^"']+)["']/);
  const packageName = namespace || applicationId || manifestPackage;
  const activity = findLauncherActivity(manifest, packageName || applicationId);
  return {
    root: project.root,
    module: module,
    packageName: packageName,
    applicationId: applicationId || packageName,
    activity: activity,
    compose: /androidx\.compose|composeOptions|buildFeatures[\s\S]{0,120}compose/.test(content),
    kotlin: /org\.jetbrains\.kotlin\.android|kotlin\("android"\)|kotlin-android/.test(content),
    composeVersion: detectComposeVersion(content),
    manifest: manifest,
  };
}

function findProject(input) {
  const root = findGradleRoot(input);
  const modules = moduleDirectories(root);
  const apps = modules.filter((module) => module.isApp);
  if (!apps.length) {
    const names = modules.map((module) => module.gradlePath || '<root>').join(', ');
    throw new Error('No Android application module found in ' + root + (names ? ' (found ' + names + ')' : '') + '.');
  }
  const module = apps.find((app) => app.gradlePath === ':app') || apps[0];
  const project = { root: root, module: module };
  return Object.assign(project, analyze(project));
}

function taskPath(module, task) {
  return module.gradlePath ? module.gradlePath + ':' + task : task;
}

// ---- Scaffolding -------------------------------------------------------------------------------

const BLOCK_START = '// ShellForge android-test:start';
const BLOCK_END = '// ShellForge android-test:end';

function dependencyLines(info) {
  const kotlin = [
    '    testImplementation("junit:junit:4.13.2")',
    '    testImplementation("org.robolectric:robolectric:' + ROBOLECTRIC_VERSION + '")',
    '    testImplementation("androidx.test:core:' + ANDROIDX_TEST_CORE + '")',
    '    testImplementation("androidx.test.ext:junit:' + ANDROIDX_TEST_JUNIT + '")',
    '    testImplementation("io.github.takahirom.roborazzi:roborazzi:' + ROBORAZZI_VERSION + '")',
  ];
  if (info.compose) {
    kotlin.push('    testImplementation("androidx.compose.ui:ui-test-junit4:' + info.composeVersion + '")');
    kotlin.push('    debugImplementation("androidx.compose.ui:ui-test-manifest:' + info.composeVersion + '")');
    kotlin.push('    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:' + ROBORAZZI_VERSION + '")');
  }
  return kotlin.join('\n');
}

function groovyDependencyLines(info) {
  const groovy = [
    "    testImplementation 'junit:junit:4.13.2'",
    "    testImplementation 'org.robolectric:robolectric:" + ROBOLECTRIC_VERSION + "'",
    "    testImplementation 'androidx.test:core:" + ANDROIDX_TEST_CORE + "'",
    "    testImplementation 'androidx.test.ext:junit:" + ANDROIDX_TEST_JUNIT + "'",
    "    testImplementation 'io.github.takahirom.roborazzi:roborazzi:" + ROBORAZZI_VERSION + "'",
  ];
  if (info.compose) {
    groovy.push("    testImplementation 'androidx.compose.ui:ui-test-junit4:" + info.composeVersion + "'");
    groovy.push("    debugImplementation 'androidx.compose.ui:ui-test-manifest:" + info.composeVersion + "'");
    groovy.push("    testImplementation 'io.github.takahirom.roborazzi:roborazzi-compose:" + ROBORAZZI_VERSION + "'");
  }
  return groovy.join('\n');
}

function scaffoldBlock(info) {
  const marker = '// Robolectric ' + ROBOLECTRIC_VERSION + ' + Roborazzi ' + ROBORAZZI_VERSION +
    '; generated by shellforge-android-test, safe to re-run.';
  if (info.module.isKts) {
    return BLOCK_START + '\n' + marker + '\n' +
      'android {\n' +
      '    testOptions {\n' +
      '        unitTests.isIncludeAndroidResources = true\n' +
      '    }\n' +
      '}\n\n' +
      'tasks.withType<Test>().configureEach {\n' +
      '    val roboTmp = File(System.getProperty("user.home"), ".cache/robo-tmp")\n' +
      '    roboTmp.mkdirs()\n' +
      '    systemProperty("java.io.tmpdir", roboTmp.absolutePath)\n' +
      '    systemProperty("roborazzi.test.record", "true")\n' +
      '    maxHeapSize = "2g"\n' +
      '}\n\n' +
      'dependencies {\n' + dependencyLines(info) + '\n' +
      '}\n' + BLOCK_END + '\n';
  }
  return BLOCK_START + '\n' + marker + '\n' +
    'android {\n' +
    '    testOptions {\n' +
    '        unitTests.includeAndroidResources = true\n' +
    '    }\n' +
    '}\n\n' +
    'tasks.withType(Test).configureEach {\n' +
    "    def roboTmp = new File(System.getProperty('user.home'), '.cache/robo-tmp')\n" +
    '    roboTmp.mkdirs()\n' +
    "    systemProperty 'java.io.tmpdir', roboTmp.absolutePath\n" +
    "    systemProperty 'roborazzi.test.record', 'true'\n" +
    "    maxHeapSize = '2g'\n" +
    '}\n\n' +
    'dependencies {\n' + groovyDependencyLines(info) + '\n' +
    '}\n' + BLOCK_END + '\n';
}

function upsertBlock(text, block) {
  const start = text.indexOf(BLOCK_START);
  const end = text.indexOf(BLOCK_END);
  if (start >= 0 && end > start) {
    return text.slice(0, start) + block + text.slice(end + BLOCK_END.length).replace(/^\s*\n/, '');
  }
  const base = text.replace(/\s+$/, '');
  return base + (base ? '\n\n' : '') + block;
}

function smokeTest(info) {
  if (!info.kotlin) return '';
  if (!info.activity) return '';
  const packageName = info.packageName;
  if (!packageName) return '';
  return `// Generated by ${ANDROID_TEST_MARKER}. Re-run shellforge-android-test init to update.
package ${packageName}

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class ShellForgeSmokeTest {

    @Test
    fun launchesAndCapturesScreenshot() {
        ActivityScenario.launch(${info.activity}::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.window.decorView.captureRoboImage(
                    "build/outputs/roborazzi/ShellForgeSmokeTest-launch.png",
                )
            }
        }
    }
}
`;
}

function scaffold(info) {
  const current = readIf(info.module.buildFile);
  const block = scaffoldBlock(info);
  const updated = upsertBlock(current, block);
  const buildChanged = writeIfChanged(info.module.buildFile, updated);

  let testFile = null;
  let testChanged = false;
  let testStatus = 'not generated';
  const test = smokeTest(info);
  if (!info.kotlin) {
    testStatus = 'Kotlin plugin not detected; starter test not generated';
  } else if (!info.activity) {
    testStatus = 'no launcher activity found; starter test not generated';
  } else if (!info.packageName) {
    testStatus = 'no namespace or applicationId found; starter test not generated';
  } else {
    testFile = path.join(
      info.module.dir, 'src', 'test', 'java',
      info.packageName.split('.').join(path.sep),
      'ShellForgeSmokeTest.kt',
    );
    const existing = readIf(testFile);
    if (existing && !existing.includes(ANDROID_TEST_MARKER)) {
      testStatus = 'kept existing ' + rel(info.root, testFile) + ' (write shellforge-android-test init to a different project or move it aside)';
      testFile = null;
    } else {
      testChanged = writeIfChanged(testFile, test);
      testStatus = rel(info.root, testFile);
    }
  }

  return {
    changed: buildChanged || testChanged,
    buildFile: rel(info.root, info.module.buildFile),
    testFile: testStatus,
  };
}

function initTool(args) {
  const info = findProject(args.project_dir);
  const result = scaffold(info);
  const lines = [
    'Android test setup: ' + info.root + (info.module.gradlePath ? ' (module ' + info.module.gradlePath + ')' : ''),
    '- Robolectric ' + ROBOLECTRIC_VERSION + ' (Linux aarch64 native graphics and SQLite)',
    '- Roborazzi ' + ROBORAZZI_VERSION + ' (screenshots -> build/outputs/roborazzi)',
    '- androidx.test core ' + ANDROIDX_TEST_CORE + ', JUnit ' + ANDROIDX_TEST_JUNIT,
    '- Compose: ' + (info.compose ? 'yes (ui-test-junit4 ' + info.composeVersion + ')' : 'not detected'),
    '- Build file: ' + result.buildFile + (result.changed ? ' (updated)' : ' (already configured)'),
    '- Smoke test: ' + result.testFile,
    '- Launcher activity: ' + (info.activity || 'not detected'),
    '- Crash bridge: ' + (bridgeEnabled() ? 'on' : 'off') + ' (Settings -> Android Testing & Debug)',
    '',
    'Run: shellforge-android-test run ' + shellQuote(info.root) + ' --filter "*ShellForgeSmokeTest"',
  ];
  return lines.join('\n');
}

// ---- Robolectric/Roborazzi run -----------------------------------------------------------------

function findTestResultDir(module) {
  const base = path.join(module.dir, 'build', 'test-results');
  if (!isDir(base)) return null;
  const names = fs.readdirSync(base, { withFileTypes: true })
    .filter((entry) => entry.isDirectory())
    .map((entry) => entry.name)
    .filter((name) => /test.*Debug.*UnitTest$/i.test(name) || /testDebugUnitTest$/i.test(name));
  if (!names.length) return null;
  names.sort((a, b) => {
    const at = fs.statSync(path.join(base, a)).mtimeMs;
    const bt = fs.statSync(path.join(base, b)).mtimeMs;
    return bt - at;
  });
  return path.join(base, names[0]);
}

function decodeXml(value) {
  return String(value || '')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&amp;/g, '&');
}

function attr(text, name) {
  const match = new RegExp('\\b' + name + '\\s*=\\s*"([^"]*)"').exec(text || '');
  return match ? decodeXml(match[1]) : '';
}

function parseJUnit(reportDir, since) {
  const summary = { tests: 0, failures: 0, errors: 0, skipped: 0, time: 0, failed: [] };
  if (!reportDir || !isDir(reportDir)) return summary;
  const files = fs.readdirSync(reportDir).filter((name) => {
    if (!/^TEST-.*\.xml$/.test(name)) return false;
    if (!since) return true;
    try {
      return fs.statSync(path.join(reportDir, name)).mtimeMs >= since;
    } catch (e) {
      return false;
    }
  });
  files.forEach((name) => {
    const xml = readIf(path.join(reportDir, name));
    const suite = xml.match(/<testsuite\b([^>]*)>/);
    if (suite) {
      summary.tests += Number(attr(suite[1], 'tests')) || 0;
      summary.failures += Number(attr(suite[1], 'failures')) || 0;
      summary.errors += Number(attr(suite[1], 'errors')) || 0;
      summary.skipped += Number(attr(suite[1], 'skipped')) || 0;
      summary.time += Number(attr(suite[1], 'time')) || 0;
    }
    const testcase = /<testcase\b([^>]*?)(?:\/>|>([\s\S]*?)<\/testcase>)/g;
    let match;
    while ((match = testcase.exec(xml)) !== null) {
      const attrs = match[1] || '';
      const body = match[2] || '';
      if (!/<failure\b|<error\b/.test(body)) continue;
      const failure = body.match(/<(failure|error)\b([^>]*)>([\s\S]*?)<\/\1>/);
      if (!failure) continue;
      const message = attr(failure[2], 'message') || attr(failure[2], 'type') || 'failed';
      const trace = decodeXml(failure[3] || '').trim();
      summary.failed.push({
        name: (attr(attrs, 'classname') || '') + '.' + (attr(attrs, 'name') || name),
        message: message,
        trace: trace.split('\n').slice(0, 10).join('\n').slice(0, 1600),
      });
    }
  });
  summary.tests = Math.max(summary.tests, summary.failed.length);
  return summary;
}

function screenshotRoots(module) {
  const base = path.join(module.dir, 'build');
  const roots = [
    path.join(base, 'outputs', 'roborazzi'),
    path.join(base, 'reports', 'roborazzi'),
    path.join(base, 'roborazzi'),
  ];
  const outputs = path.join(base, 'outputs');
  if (isDir(outputs)) {
    const walk = (dir, depth) => {
      if (depth > 4) return;
      let entries = [];
      try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch (e) { return; }
      entries.filter((entry) => entry.isDirectory()).forEach((entry) => {
        const child = path.join(dir, entry.name);
        if (entry.name === 'roborazzi') roots.push(child);
        else if (depth < 3) walk(child, depth + 1);
      });
    };
    walk(outputs, 0);
  }
  return unique(roots);
}

function pngFiles(dir) {
  if (!isDir(dir)) return [];
  const found = [];
  const walk = (current, depth) => {
    if (depth > 5) return;
    let entries = [];
    try { entries = fs.readdirSync(current, { withFileTypes: true }); } catch (e) { return; }
    entries.forEach((entry) => {
      const child = path.join(current, entry.name);
      if (entry.isDirectory()) walk(child, depth + 1);
      else if (entry.isFile() && /\.png$/i.test(entry.name)) found.push(child);
    });
  };
  walk(dir, 0);
  return found;
}

function findScreenshots(info, since) {
  const modules = [info.module.dir];
  try {
    fs.readdirSync(info.root, { withFileTypes: true })
      .filter((entry) => entry.isDirectory() && !entry.name.startsWith('.') && entry.name !== 'build')
      .forEach((entry) => modules.push(path.join(info.root, entry.name)));
  } catch (e) { /* ignore */ }
  const files = [];
  unique(modules).forEach((module) => {
    const add = (file) => {
      const stat = fs.statSync(file);
      if (!since || stat.mtimeMs >= since) {
        files.push({ file: file, mtime: stat.mtimeMs, size: stat.size });
      }
    };
    screenshotRoots({ dir: module }).forEach((root) => {
      pngFiles(root).forEach(add);
    });
    // Custom screenshot outputs: only PNGs whose path says "screenshot" or "roborazzi",
    // so generated icons and other build art stay out of the list.
    const outputs = path.join(module, 'build', 'outputs');
    if (isDir(outputs)) {
      pngFiles(outputs).forEach((file) => {
        const relative = path.relative(outputs, file).split(path.sep).join('/').toLowerCase();
        if (relative.includes('screenshot') || relative.includes('roborazzi')) add(file);
      });
    }
  });
  files.sort((a, b) => b.mtime - a.mtime);
  return unique(files.map((item) => item.file)).map((file) => {
    const stat = fs.statSync(file);
    return { file: file, mtime: stat.mtimeMs, size: stat.size };
  }).filter((item) => !since || item.mtime >= since)
    .sort((a, b) => b.mtime - a.mtime);
}

function runTool(args) {
  const info = findProject(args.project_dir);
  const current = readIf(info.module.buildFile);
  let scaffolded = false;
  if (!current.includes(BLOCK_START)) {
    scaffold(info);
    scaffolded = true;
  }
  const filter = String(args.test_filter || '').trim();
  if (filter && !/^[A-Za-z0-9_.$*? -]+$/.test(filter)) {
    throw new Error('test_filter may only contain letters, digits, _ . $ * ? space and -');
  }
  fs.mkdirSync(ROBO_TMP, { recursive: true });

  // Force the test task to run. Deleting its declared outputs is compatible with older Gradle
  // versions (no --rerun) and prevents a previous run's green XML from being reported as new.
  for (const dir of [
    path.join(info.module.dir, 'build', 'test-results', 'testDebugUnitTest'),
    path.join(info.module.dir, 'build', 'reports', 'tests', 'testDebugUnitTest'),
  ]) {
    try { fs.rmSync(dir, { recursive: true, force: true }); } catch (e) { /* ignore */ }
  }

  const wrapper = path.join(info.root, 'gradlew');
  let command;
  let commandArgs = [];
  if (isFile(wrapper)) {
    try { fs.accessSync(wrapper, fs.constants.X_OK); command = wrapper; }
    catch (e) { command = 'sh'; commandArgs.push(wrapper); }
  } else {
    command = 'gradle';
  }
  commandArgs.push('-Djava.io.tmpdir=' + ROBO_TMP, '--console=plain', taskPath(info.module, 'testDebugUnitTest'));
  if (filter) commandArgs.push('--tests', filter);

  const started = Date.now();
  const result = spawnSync(command, commandArgs, {
    cwd: info.root,
    encoding: 'utf8',
    timeout: 20 * 60 * 1000,
    maxBuffer: 64 * 1024 * 1024,
    env: Object.assign({}, process.env, { TMPDIR: ROBO_TMP }),
  });
  const output = String(result.stdout || '') + (result.stderr ? '\n' + result.stderr : '');
  const reportDir = findTestResultDir(info.module);
  // Only this run's XML: a compile failure must not report a previous run's green results.
  const summary = parseJUnit(reportDir, started - 5000);
  const shots = findScreenshots(info, started - 5000);

  const lines = [];
  lines.push('Android test run: ' + info.root + (info.module.gradlePath ? ' (module ' + info.module.gradlePath + ')' : ''));
  if (scaffolded) lines.push('Scaffolded Robolectric/Roborazzi support automatically (run android_test_init to see the files).');
  if (summary.tests || summary.failed.length) {
    const passed = Math.max(0, summary.tests - summary.failures - summary.errors - summary.skipped);
    lines.push(summary.tests + ' tests, ' + passed + ' passed, ' + (summary.failures + summary.errors) + ' failed, ' + summary.skipped + ' skipped' +
      (summary.time ? ' (' + summary.time.toFixed(1) + 's)' : ''));
    summary.failed.forEach((failure) => {
      lines.push('');
      lines.push('FAILED ' + failure.name);
      if (failure.message) lines.push('  ' + trimText(failure.message, 500).replace(/\n/g, '\n  '));
      if (failure.trace) lines.push('  ' + failure.trace.replace(/\n/g, '\n  '));
    });
  } else if (result.error && result.error.code === 'ETIMEDOUT') {
    lines.push('Gradle timed out after 20 minutes.');
  } else {
    lines.push('No JUnit XML reports found' + (result.status === 0 ? '.' : ' (Gradle exited with ' + result.status + ').'));
  }
  if (shots.length) {
    lines.push('');
    lines.push('Screenshots (' + shots.length + '):');
    shots.slice(0, 30).forEach((shot) => {
      lines.push('  ' + path.relative(info.root, shot.file).split(path.sep).join('/') + '  ' + formatTime(shot.mtime) + '  ' + humanSize(shot.size));
    });
  } else {
    lines.push('');
    lines.push('No new PNG screenshots. Tests must call captureRoboImage (the generated smoke test does).');
  }
  if (result.status !== 0) {
    const tail = output.trim().split('\n').filter(Boolean).slice(-18).join('\n');
    if (tail) {
      lines.push('');
      lines.push('Gradle output (tail):');
      lines.push(trimText(tail, 3500));
    }
  }
  const failed = result.status !== 0 || summary.failures + summary.errors > 0;
  return { text: lines.join('\n'), isError: failed };
}

// ---- Screenshots -------------------------------------------------------------------------------

function screenshotsTool(args) {
  const info = findProject(args.project_dir);
  const limit = Math.max(1, Math.min(200, Number(args.limit) || 30));
  const shots = findScreenshots(info, 0).slice(0, limit);
  if (!shots.length) {
    return 'No Robolectric/Roborazzi screenshots in ' + info.root + '.\n' +
      'Run: shellforge-android-test init ' + shellQuote(info.root) + '\n' +
      'Then: shellforge-android-test run ' + shellQuote(info.root) + ' --filter "*ShellForgeSmokeTest"\n' +
      'Expected folder: app/build/outputs/roborazzi';
  }
  const lines = ['Screenshots in ' + info.root + ' (' + shots.length + '):'];
  shots.forEach((shot) => {
    const name = path.basename(shot.file, '.png');
    lines.push('- ' + shot.file);
    lines.push('  ' + name + '  ' + formatTime(shot.mtime) + '  ' + humanSize(shot.size));
  });
  return lines.join('\n');
}

// ---- Real-device crashes -----------------------------------------------------------------------

function safePackageName(name) {
  const cleaned = String(name || '').replace(/[^A-Za-z0-9._-]/g, '_').slice(0, 120);
  return cleaned && cleaned !== '.' && cleaned !== '..' ? cleaned : 'unknown';
}

function readJsonLines(file) {
  const text = readIf(file);
  const reports = [];
  text.split('\n').forEach((line) => {
    if (!line.trim()) return;
    try {
      const parsed = JSON.parse(line);
      if (parsed && parsed.package_name) {
        parsed.__file = file;
        reports.push(parsed);
      }
    } catch (e) { /* ignore a torn final line */ }
  });
  return reports;
}

function readCrashDir(dir) {
  const reports = readJsonLines(path.join(dir, 'history.jsonl'));
  const latest = path.join(dir, 'latest.json');
  if (isFile(latest)) {
    try {
      const parsed = JSON.parse(readIf(latest));
      if (parsed && parsed.package_name) {
        const known = reports.some((report) => report.timestamp === parsed.timestamp && report.stack_trace === parsed.stack_trace);
        if (!known) {
          parsed.__file = latest;
          reports.push(parsed);
        }
      }
    } catch (e) { /* ignore */ }
  }
  return reports;
}

function loadCrashes(packageName, limit) {
  const all = [];
  if (packageName) {
    const dir = path.join(CRASH_ROOT, safePackageName(packageName));
    readCrashDir(dir).forEach((report) => all.push(report));
  } else if (isDir(CRASH_ROOT)) {
    let entries = [];
    try { entries = fs.readdirSync(CRASH_ROOT, { withFileTypes: true }); } catch (e) { entries = []; }
    entries.filter((entry) => entry.isDirectory()).forEach((entry) => {
      readCrashDir(path.join(CRASH_ROOT, entry.name)).forEach((report) => all.push(report));
    });
  }
  all.sort((a, b) => (Number(b.received_at) || Number(b.timestamp) || 0) - (Number(a.received_at) || Number(a.timestamp) || 0));
  return all.slice(0, limit);
}

function crashesTool(args) {
  const limit = Math.max(1, Math.min(50, Number(args.limit) || 10));
  const reports = loadCrashes(args.package_name, limit);
  if (!reports.length) {
    return 'No real-device crashes captured' + (args.package_name ? ' for ' + args.package_name : '') + '.\n' +
      'Enable the crash bridge in AKN Foundry: Settings -> Device testing -> Android Testing & Debug.\n' +
      'Then rebuild and install a debug APK; release builds are never touched.';
  }
  const lines = ['Device crashes (' + reports.length + '):'];
  reports.forEach((report) => {
    const stack = String(report.stack_trace || '').trim().split('\n');
    const logcat = String(report.own_logcat || report.logcat || '').trim();
    lines.push('');
    lines.push(formatTime(report.received_at || report.timestamp) + '  ' + report.package_name +
      (report.app_version ? '  ' + report.app_version : '') +
      (report.thread_name ? '  thread ' + report.thread_name : ''));
    lines.push(stack.slice(0, 8).map((line) => '  ' + line).join('\n'));
    if (stack.length > 8) lines.push('  ... ' + (stack.length - 8) + ' more stack lines');
    if (logcat) {
      const logLines = logcat.split('\n');
      lines.push('  logcat: ' + logLines.length + ' lines (own PID only, last ' + Math.min(6, logLines.length) + ' shown)');
      logLines.slice(-6).forEach((line) => lines.push('    ' + line));
    }
    lines.push('  ' + report.__file);
  });
  return lines.join('\n');
}

// ---- Crash bridge control ----------------------------------------------------------------------

function bridgeLinkState() {
  try {
    const stat = fs.lstatSync(GRADLE_INIT_LINK);
    if (stat.isSymbolicLink()) {
      const target = fs.readlinkSync(GRADLE_INIT_LINK);
      return { exists: true, link: true, target: target, ours: path.resolve(path.dirname(GRADLE_INIT_LINK), target) === path.resolve(BRIDGE_SCRIPT) };
    }
    return { exists: true, link: false, ours: readIf(GRADLE_INIT_LINK).includes(BRIDGE_MARKER) };
  } catch (e) {
    return { exists: false, link: false, ours: false };
  }
}

function bridgeEnabled() {
  const state = bridgeLinkState();
  return state.exists && state.ours;
}

function installedBridgeTemplate() {
  let template = readIf(BRIDGE_TEMPLATE);
  if (!template) template = readIf(BRIDGE_SCRIPT);
  if (!template) {
    throw new Error('The crash bridge template is not installed yet. Open AKN Foundry once, or run shellforge-setup, then try again.');
  }
  return template.replace(/@SHELLFORGE_PACKAGE@/g, process.env.SHELLFORGE_PACKAGE || 'com.akn.shellforge');
}

function enableBridge() {
  const template = installedBridgeTemplate();
  writeIfChanged(BRIDGE_SCRIPT, template, 0o644);
  fs.mkdirSync(GRADLE_INIT_DIR, { recursive: true });
  if (fs.existsSync(GRADLE_INIT_LINK) || bridgeLinkState().exists) {
    const state = bridgeLinkState();
    if (!state.ours) {
      throw new Error('Refusing to replace ' + GRADLE_INIT_LINK + ': it is not an AKN Foundry bridge.');
    }
    fs.rmSync(GRADLE_INIT_LINK, { force: true });
  }
  try {
    fs.symlinkSync(BRIDGE_SCRIPT, GRADLE_INIT_LINK);
  } catch (e) {
    fs.copyFileSync(BRIDGE_SCRIPT, GRADLE_INIT_LINK);
    try { fs.chmodSync(GRADLE_INIT_LINK, 0o644); } catch (ignored) { /* ignore */ }
  }
  return 'Crash bridge enabled for future Gradle builds.\n' +
    'Script: ' + BRIDGE_SCRIPT + '\n' +
    'Link:   ' + GRADLE_INIT_LINK + '\n' +
    'Rebuild a debug APK (for example ./gradlew :app:assembleDebug) to include it. Release builds are never modified.';
}

function disableBridge() {
  if (bridgeLinkState().exists) {
    if (!bridgeLinkState().ours) {
      throw new Error('Refusing to remove ' + GRADLE_INIT_LINK + ': it is not an AKN Foundry bridge.');
    }
    fs.rmSync(GRADLE_INIT_LINK, { force: true });
  }
  return 'Crash bridge disabled. Existing debug APKs keep their reporter until they are rebuilt; release builds were never touched.';
}

function bridgeStatus() {
  const state = bridgeLinkState();
  return 'Crash bridge: ' + (state.exists && state.ours ? 'enabled' : 'disabled') + '\n' +
    'Script: ' + (isFile(BRIDGE_SCRIPT) ? BRIDGE_SCRIPT : 'not installed') + '\n' +
    'Gradle init link: ' + (state.exists ? GRADLE_INIT_LINK + (state.link ? ' -> ' + state.target : ' (copy)') : 'not present') + '\n' +
    'Scope: debug builds only; release builds are never modified.';
}

// ---- MCP ---------------------------------------------------------------------------------------

const TOOLS = [
  {
    name: 'android_test_init',
    description: 'Scaffold Robolectric 4.18.1 + Roborazzi screenshot tests in an Android project. Adds missing test dependencies and a smoke test that launches the main Activity and saves a PNG. Safe to re-run.',
    props: {
      project_dir: { type: 'string', description: 'Android project folder (defaults to the current directory).' },
    },
    run: (args) => initTool({ project_dir: args.project_dir }),
  },
  {
    name: 'android_test_run',
    description: 'Run ./gradlew testDebugUnitTest on the phone CPU with Robolectric/Roborazzi, parse JUnit XML, and report passed/failed tests, trimmed failures, and new PNG screenshots.',
    props: {
      project_dir: { type: 'string', description: 'Android project folder.' },
      test_filter: { type: 'string', description: 'Optional Gradle --tests pattern, e.g. *ShellForgeSmokeTest or com.example.MainTest.' },
    },
    run: (args) => runTool(args),
  },
  {
    name: 'android_test_screenshots',
    description: 'List rendered Robolectric/Roborazzi PNG screenshots with absolute paths, test names, timestamps, and sizes so a multimodal agent can look at them.',
    props: {
      project_dir: { type: 'string', description: 'Android project folder.' },
      limit: { type: 'number', description: 'Maximum screenshots to list (default 30).' },
    },
    run: (args) => screenshotsTool(args),
  },
  {
    name: 'android_device_crashes',
    description: 'Read real-device crashes captured by AKN Foundry\'s zero-ADB debug bridge, with stack trace, app version, thread, and own-process logcat. No ADB or Developer Options needed.',
    props: {
      package_name: { type: 'string', description: 'Optional application id, e.g. com.example.app. Omit for all apps.' },
      limit: { type: 'number', description: 'Maximum crash reports to show (default 10).' },
    },
    run: (args) => crashesTool(args),
  },
  {
    name: 'android_test_bridge',
    description: 'Show or change the debug-only zero-ADB crash bridge. enabled=true links the Gradle init script; enabled=false removes it. Release builds are never touched.',
    props: {
      enabled: { type: 'boolean', description: 'true to enable, false to disable, omit to show status.' },
    },
    run: (args) => {
      if (args.enabled === true) return enableBridge();
      if (args.enabled === false) return disableBridge();
      return bridgeStatus();
    },
  },
];

function mcp() {
  const send = (msg) => process.stdout.write(JSON.stringify(msg) + '\n');
  const readline = require('readline').createInterface({ input: process.stdin });
  readline.on('line', async (line) => {
    if (!line.trim()) return;
    let msg;
    try { msg = JSON.parse(line); } catch (e) { return; }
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
            serverInfo: { name: 'shellforge-android-test', version: VERSION },
            instructions: 'Use android_test_init once in an Android project, then android_test_run. Read the PNG paths with android_test_screenshots and look at the images. For crashes from an installed debug build, enable android_test_bridge, rebuild/install the app, then call android_device_crashes. No emulator, ADB, or Developer Options are involved.',
          },
        });
      } else if (method === 'ping') {
        send({ jsonrpc: '2.0', id, result: {} });
      } else if (method === 'tools/list') {
        send({
          jsonrpc: '2.0',
          id,
          result: {
            tools: TOOLS.map((tool) => ({
              name: tool.name,
              description: tool.description,
              inputSchema: { type: 'object', properties: tool.props, required: [] },
            })),
          },
        });
      } else if (method === 'tools/call') {
        const tool = TOOLS.find((candidate) => candidate.name === params.name);
        if (!tool) throw new Error('Unknown tool ' + params.name);
        const result = await tool.run(params.arguments || {});
        const text = typeof result === 'string' ? result : result.text;
        const isError = typeof result === 'object' && result ? !!result.isError : false;
        send({ jsonrpc: '2.0', id, result: { content: [{ type: 'text', text: text || 'Done.' }], isError: isError } });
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

const HELP = `shellforge-android-test: zero-ADB Android UI tests and crash reports.

  init [project]                 scaffold Robolectric 4.18.1 + Roborazzi + a smoke test
  run [project] [--filter PAT]   run testDebugUnitTest, summarize JUnit XML, list new PNGs
  screenshots [project]          list rendered PNGs with paths, test names and timestamps
  crashes [package]              read real-device crashes captured by AKN Foundry
  enable-bridge                  turn on the debug-only zero-ADB crash bridge
  disable-bridge                 turn it off for future builds
  bridge-status                  show whether the Gradle init link is active
  mcp                            run as an MCP server on stdio

Screenshots land in <module>/build/outputs/roborazzi. The crash bridge adds a tiny provider to
debug builds only; neither app needs INTERNET, ADB, or Developer Options.`;

function cli(argv) {
  const [cmd, ...rest] = argv;
  const option = (name) => {
    const index = rest.indexOf(name);
    if (index < 0) return undefined;
    const value = rest[index + 1];
    rest.splice(index, 2);
    return value;
  };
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
    case 'init': {
      console.log(initTool({ project_dir: rest[0] }));
      return 0;
    }
    case 'run': {
      let filter = option('--filter');
      if (!filter && rest[1] && !String(rest[1]).startsWith('--')) filter = rest[1];
      const result = runTool({ project_dir: rest[0], test_filter: filter });
      console.log(result.text);
      return result.isError ? 1 : 0;
    }
    case 'screenshots': {
      const limit = option('--limit');
      console.log(screenshotsTool({ project_dir: rest[0], limit: limit ? Number(limit) : undefined }));
      return 0;
    }
    case 'crashes': {
      const limit = option('--limit');
      console.log(crashesTool({ package_name: rest[0], limit: limit ? Number(limit) : undefined }));
      return 0;
    }
    case 'enable-bridge':
      console.log(enableBridge());
      return 0;
    case 'disable-bridge':
      console.log(disableBridge());
      return 0;
    case 'bridge-status':
      console.log(bridgeStatus());
      return 0;
    default:
      console.error('Unknown command: ' + cmd + '\n\n' + HELP);
      return 2;
  }
}

Promise.resolve()
  .then(() => cli(process.argv.slice(2)))
  .then((code) => {
    if (code !== null && code !== undefined) process.exitCode = code;
  })
  .catch((error) => {
    console.error(error.message);
    process.exitCode = 1;
  });
