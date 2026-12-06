const net = require('node:net');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const command = path.basename(process.argv[1]);
let socketName = '';
try { socketName = fs.readFileSync('/opt/luma/socket-name', 'utf8').trim(); } catch {}
if (!socketName) socketName = process.env.LUMA_NATIVE_SOCKET || '';
let token = '';
try { token = fs.readFileSync('/opt/luma/native-bridge.token', 'utf8').trim(); } catch {}
if (!socketName || !/^[0-9a-f]{64}$/.test(token)) {
  process.stderr.write('Luma native: bridge credentials unavailable\n');
  process.exit(1);
}
function hmacHex(secret, message) {
  return crypto.createHmac('sha256', secret).update(message, 'utf8').digest('hex');
}
function timingSafeHexEqual(expected, actual) {
  if (typeof actual !== 'string' || actual.length !== expected.length || !/^[0-9a-f]+$/.test(actual)) return false;
  return crypto.timingSafeEqual(Buffer.from(expected, 'hex'), Buffer.from(actual, 'hex'));
}
const aliases = {'luma-compute-check':'compute-check', 'android-run':'android-run', 'adb-shell':'adb-shell', 'shizuku':'adb-shell', 'rish':'adb-shell'};
const clientNonce = crypto.randomBytes(16).toString('hex');
const socket = net.createConnection({path:'\0'+socketName});
let pending = '', exited = false, authenticated = false;
function send(value) { if(!socket.destroyed)socket.write(JSON.stringify(value)+'\n'); }
socket.on('connect', () => {
  send({auth:'hello',clientNonce});
});
socket.setEncoding('utf8');
socket.on('data', data => {
  pending += data;
  let at;
  while((at=pending.indexOf('\n'))>=0) {
    const line=pending.slice(0,at);pending=pending.slice(at+1);
    try {
      const event=JSON.parse(line);
      if(!authenticated) {
        if(event.auth!=='challenge'||typeof event.serverNonce!=='string'||!/^[0-9a-f]{32,64}$/.test(event.serverNonce)) {
          process.stderr.write('Luma native: authentication failed\n');socket.destroy();process.exitCode=1;return;
        }
        const expectedServer=hmacHex(token,'luma-bridge-server:'+clientNonce+':'+event.serverNonce);
        if(!timingSafeHexEqual(expectedServer,event.serverProof)) {
          process.stderr.write('Luma native: server verification failed\n');socket.destroy();process.exitCode=1;return;
        }
        const clientProof=hmacHex(token,'luma-bridge-client:'+clientNonce+':'+event.serverNonce);
        authenticated=true;
        send({auth:'verify',clientProof});
        send({command:aliases[command]||command,args:process.argv.slice(2),cwd:process.cwd()});
        if(!process.stdin.isTTY) {
          process.stdin.on('data', chunk => send({stdin:chunk.toString('base64')}));
          process.stdin.on('end', () => send({eof:true}));
        }
        continue;
      }
      if(event.stdout)process.stdout.write(Buffer.from(event.stdout,'base64'));
      if(event.stderr)process.stderr.write(Buffer.from(event.stderr,'base64'));
      if(event.error)process.stderr.write(event.error+'\n');
      if(event.exit!==undefined){exited=true;process.exitCode=event.exit;socket.end();process.stdin.pause();}
    } catch(error) { process.stderr.write('Invalid native response: '+error.message+'\n');socket.destroy();process.exitCode=1; }
  }
});
socket.on('error', error => {process.stderr.write('Luma native: '+error.message+'\n');process.exitCode=1;process.stdin.pause();});
socket.on('close', () => {if(!exited)process.exitCode=1;process.stdin.pause();});
process.on('SIGINT', () => { if(authenticated) send({signal:'INT'}); else { socket.destroy(); process.exitCode=1; } });
process.on('SIGTERM', () => { if(authenticated) { send({signal:'TERM'}); socket.end(); } else { socket.destroy(); process.exitCode=1; } });
