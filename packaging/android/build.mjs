#!/usr/bin/env node
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import {parseArgs} from 'node:util';
import {zipEntries} from '../../scripts/setup.mjs';
import {integrateAndroidEditor} from './editor-integration.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const project = path.resolve(here, '../..');
const {values} = parseArgs({options: {sdk:{type:'string'}, jdk:{type:'string'}, runtime:{type:'string'},
  keystore:{type:'string'}, output:{type:'string'}, debug:{type:'boolean'}}});
for (const key of ['sdk', 'jdk', 'runtime', 'keystore', 'output']) {
  if (!values[key] || !path.isAbsolute(values[key])) throw Error('Provide an absolute --' + key + ' path.');
}
if (!values.output.endsWith('.apk')) throw Error('The output must use the .apk extension.');
const readJson = async path => JSON.parse(await fs.readFile(path,'utf8'));
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex');
const {version} = await readJson(path.join(project,'package.json'));
const {revision,versionCode:code} = await readJson(path.join(here,'version.json'));
if (!/^\d+\.\d+\.\d+$/.test(version) || !Number.isSafeInteger(revision) || revision < 1
    || !Number.isSafeInteger(code) || code < 1 || code > 2100000000) throw Error('Invalid APK version.');
const androidVersion = version + '-android.' + revision;
const api = '35';
const minimum = '26';
const tools = path.join(values.sdk,'build-tools','35.0.0');
const sdkPlatform = path.join(values.sdk,'platforms','android-'+api,'android.jar');
const exe = process.platform==='win32' ? '.exe' : '';
const tool = name => path.join(tools,name+exe);
const java = name => path.join(values.jdk,'bin',name+exe);
const runtime = path.join(values.runtime,'core');
const lock = await readJson(path.join(project,'runtime-lock.json'));
const runtimeReceipt = await readJson(path.join(values.runtime,'.preserved-runtime.json'));
const core = await readJson(path.join(runtime,'.pwh-install.json'));
if (runtimeReceipt.archiveSha256 !== lock.runtime.sha256 || runtimeReceipt.id !== lock.id || core.pwhRevision !== lock.id) {
  throw Error('Install the pinned Pwh runtime before building Android.');
}
const client = path.join(project,'client');
const marker = await readJson(path.join(client,'.pwh-install.json'));
if (marker.version !== version || marker.kind !== 'studio-inline') throw Error('Rebuild the common editor first.');
const verifiedBytes = async (source, expected) => {
  const bytes = await fs.readFile(source);
  if (sha256(bytes) !== expected) throw Error(path.basename(source)+' does not match its build record.');
  return bytes;
};
const wasm = await verifiedBytes(path.join(runtime,'rhwp_bg.wasm'),core.files['rhwp_bg.wasm']);
await verifiedBytes(path.join(runtime,'rhwp.js'),core.files['rhwp.js']);
const [editor,css,body] = await Promise.all(['editor.js','rhwp-studio.css','editor-body.html'].map(name =>
  verifiedBytes(path.join(client,name),marker.files[name])));
const androidEditor = Buffer.from(integrateAndroidEditor(editor.toString('utf8')));
const outputDirectory = path.dirname(values.output);
await fs.mkdir(outputDirectory,{recursive:true});
const stage = await fs.mkdtemp(path.join(os.tmpdir(),'pwh-android-build-'));
const staged = name => path.join(stage,name);
const run = (file,args) => {
  const result = spawnSync(file,args,{stdio:'inherit',windowsHide:true});
  if (result.error) throw result.error;
  if (result.status !== 0) throw Error(path.basename(file)+' exited with '+result.status);
};
try {
  const web = staged('assets');
  const classes = staged('classes');
  const dex = staged('dex');
  await Promise.all([web,classes,dex].map(directory=>fs.mkdir(directory,{recursive:true})));
  for (const name of ['mobile.css','mobile.mjs']) await fs.copyFile(path.join(here,'web',name),path.join(web,name));
  await fs.copyFile(path.join(project,'src','base64-bytes.mjs'),path.join(web,'base64-bytes.mjs'));
  await fs.copyFile(path.join(project,'src','auto-fill-lists.mjs'),path.join(web,'auto-fill-lists.mjs'));
  await fs.copyFile(path.join(here,'res','drawable-nodpi','pwh_icon.png'),path.join(web,'pwh-icon.png'));
  await fs.copyFile(path.join(project,'LICENSE'),path.join(staged('assets'),'Pwh-LICENSE.txt'));
  await fs.copyFile(path.join(project,'THIRD_PARTY_NOTICES.md'),path.join(staged('assets'),'THIRD_PARTY_NOTICES.md'));
  await fs.copyFile(path.join(runtime,'LICENSE'),path.join(staged('assets'),'rhwp-LICENSE.txt'));
  const html = await fs.readFile(path.join(here,'web','index.html'),'utf8');
  const engine = await import(pathToFileURL(path.join(runtime,'rhwp.js')).href);
  await engine.default({module_or_path:wasm});
  const empty = engine.HwpDocument.createEmpty();
  let blank;
  try { empty.createBlankDocument(); blank = Buffer.from(empty.exportHwpx()); } finally { empty.free(); }
  for (const [name,bytes] of Object.entries({'index.html':html.replace('<!-- PWH_STUDIO_BODY -->',()=>body.toString('utf8')),
    'editor.js':androidEditor,'rhwp-studio.css':css,'rhwp_bg.wasm':wasm,'blank.hwpx':blank})) {
    await fs.writeFile(path.join(web,name),bytes);
  }

  const manifestTemplate = await fs.readFile(path.join(here,'AndroidManifest.xml'),'utf8');
  const manifest = staged('AndroidManifest.xml');
  await fs.writeFile(manifest,values.debug ? manifestTemplate.replace('<application','<application android:debuggable="true"') : manifestTemplate);
  const compiled = staged('resources.zip');
  const unaligned = staged('unaligned.apk');
  const unsigned = staged('unsigned.apk');
  const signed = staged('signed.apk');
  const platform = staged('android.jar');
  await fs.copyFile(sdkPlatform,platform);
  await fs.cp(path.join(here,'res'),staged('res'),{recursive:true});
  run(tool('aapt2'),['compile','--dir',staged('res'),'-o',compiled]);
  run(tool('aapt2'),['link','-I',platform,'--manifest',manifest,'--min-sdk-version',minimum,'--target-sdk-version',api,
    '--version-name',androidVersion,'--version-code',String(code),'-A',staged('assets'),'-o',unaligned,compiled]);
  const javaSources = path.join(here,'java/win/stoom/pwh/preview');
  const javaFiles = (await fs.readdir(javaSources)).filter(name=>name.endsWith('.java')).map(name=>path.join(javaSources,name));
  run(java('javac'),['-encoding','UTF-8','--release','8','-classpath',platform,'-d',classes,...javaFiles]);
  const classPaths = (await fs.readdir(classes,{recursive:true})).filter(name=>name.endsWith('.class')).map(name=>path.join(classes,name));
  run(java('java'),['-cp',path.join(tools,'lib','d8.jar'),'com.android.tools.r8.D8','--release',
    '--min-api',minimum,'--lib',platform,'--output',dex,...classPaths]);
  run(java('jar'),['uf',unaligned,'-C',dex,'classes.dex']);
  run(tool('zipalign'),['-f','-p','4',unaligned,unsigned]);
  try { await fs.access(values.keystore); } catch (error) {
    if (error.code !== 'ENOENT') throw error;
    await fs.mkdir(path.dirname(values.keystore),{recursive:true});
    run(java('keytool'),['-genkeypair','-keystore',values.keystore,'-storepass','android','-keypass','android',
      '-alias','pwh-android-preview','-keyalg','RSA','-keysize','2048','-validity','3650','-dname','CN=Pwh Android Preview']);
  }
  run(java('java'),['-jar',path.join(tools,'lib','apksigner.jar'),'sign','--ks',values.keystore,'--ks-pass','pass:android',
    '--key-pass','pass:android','--ks-key-alias','pwh-android-preview','--out',signed,unsigned]);
  run(tool('zipalign'),['-c','-p','4',signed]);
  run(java('java'),['-jar',path.join(tools,'lib','apksigner.jar'),'verify','--verbose',signed]);
  const apk = await fs.readFile(signed);
  const bundled = zipEntries(apk);
  for (const [name,expected] of [['assets/editor.js',sha256(androidEditor)],['assets/rhwp_bg.wasm',core.files['rhwp_bg.wasm']]]) {
    const entry = bundled.find(entry=>entry.name===name);
    if (!entry || sha256(entry.read()) !== expected) throw Error(name+' missing or changed during packaging.');
  }
  await fs.writeFile(values.output,apk,{flag:'wx'});
  console.log(JSON.stringify({output:values.output,package:'win.stoom.pwh.preview',version:androidVersion,versionCode:code,
    minApi:Number(minimum),core:lock.id,baseEditorSha256:marker.files['editor.js'],androidEditorSha256:sha256(androidEditor),
    debuggable:!!values.debug,sha256:sha256(apk),bytes:apk.length}));
} finally {
  await fs.rm(stage,{recursive:true,force:true});
}
