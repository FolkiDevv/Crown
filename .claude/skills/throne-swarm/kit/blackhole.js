// A server that "hangs without an answer" on the stand, without `docker pause`.
//
// usage: node blackhole.js <ctl-file> <listen-port>:<target-port> [...]
//   Listens on 127.0.0.1:<listen-port> (the emulator reaches it as 10.0.2.2) and relays to 127.0.0.1:<target-port>,
//   where the real stand server is published. Give the app the listen port.
//   `echo down > <ctl-file>`: new connections are accepted and never answered, live ones stop passing data.
//   `echo up > <ctl-file>` (or no file): relay again. New connections pick it up at once, the check runs every 100 ms.
//
// Why not `docker pause`: Docker Desktop keeps accepting connections to a paused container's published port, and while
// the emulator holds such connections its whole link to the host stalls. Connects to every other address, the internet
// included, time out for seconds at a time. The core then rightly decides the local network is down (issue #111),
// which is not what a phone in a whitelisted network sees.
const net = require('net');
const fs = require('fs');

const [ctl, ...pairs] = process.argv.slice(2);
if (!ctl || pairs.length === 0) {
  console.error('usage: node blackhole.js <ctl-file> <listen-port>:<target-port> [...]');
  process.exit(2);
}
const isDown = () => {
  try { return fs.readFileSync(ctl, 'utf8').trim() === 'down'; } catch { return false; }
};
const swallow = (socket) => { socket.removeAllListeners('data'); socket.on('data', () => {}); };

let down = isDown();
const live = new Set();
setInterval(() => {
  const now = isDown();
  if (now && !down) for (const link of live) link.cut();
  down = now;
}, 100);

for (const pair of pairs) {
  const [listenPort, targetPort] = pair.split(':').map(Number);
  net.createServer((client) => {
    client.on('error', () => {});
    client.setNoDelay(true);
    if (down) { swallow(client); return; }   // accepted, read, never answered
    const upstream = net.connect(targetPort, '127.0.0.1');
    upstream.on('error', () => client.destroy());
    upstream.setNoDelay(true);
    const link = {
      cut() {
        client.unpipe(upstream); upstream.unpipe(client);
        swallow(client); swallow(upstream);
        live.delete(link);
      },
    };
    live.add(link);
    client.pipe(upstream); upstream.pipe(client);
    const close = () => { live.delete(link); client.destroy(); upstream.destroy(); };
    client.on('close', close); upstream.on('close', close);
  }).listen(listenPort, '127.0.0.1');
}
console.log(`blackhole relay ${pairs.join(' ')}, ctl ${ctl}`);
