import fs from 'node:fs';
import path from 'node:path';

const packetSize = 188;
const files = process.argv.slice(2);
if (!files.length) {
  console.error('Usage: node Inspect-Ts.mjs CAPTURE.ts [OTHER_CAPTURE.ts ...]');
  process.exit(2);
}

function crcOk(section) {
  let crc = 0xffffffff;
  for (const byte of section) {
    crc ^= byte << 24;
    for (let i = 0; i < 8; i++) crc = (crc << 1) ^ ((crc >>> 31) ? 0x04c11db7 : 0);
  }
  return crc === 0;
}

function inspect(file) {
  const data = fs.readFileSync(file);
  const firstSync = data.findIndex((byte, i) =>
    byte === 0x47 && [1, 2, 3, 4].every(n => data[i + n * packetSize] === 0x47));
  const pmtPids = new Set();
  const h264Pids = new Set();
  const previous = new Map();
  const sections = new Map();
  const pes = new Map();
  const events = {};
  const times = fs.existsSync(file + '.times') ? fs.readFileSync(file + '.times', 'utf8')
    .trim().split(/\r?\n/).filter(Boolean).map(line => line.split(' ').map(Number)) : [];
  let syncErrors = 0;
  let continuityErrors = 0;
  let transportErrors = 0;
  let end = Math.max(0, firstSync);

  function mark(name, offset) {
    if (events[name]) return;
    let lo = 0, hi = times.length;
    while (lo < hi) {
      const mid = Math.floor((lo + hi) / 2);
      if (times[mid][0] <= offset) lo = mid + 1;
      else hi = mid;
    }
    events[name] = { offset, elapsedMs: lo ? (times[lo - 1][1] - times[0][1]) / 1000 : null };
  }

  function psi(pid, bytes, offset) {
    let pending = Buffer.concat([sections.get(pid) ?? Buffer.alloc(0), bytes]);
    while (pending.length >= 3 && pending[0] !== 0xff) {
      const length = 3 + (pending.readUInt16BE(1) & 0x0fff);
      if (length > 1024 || length < 12) { sections.delete(pid); return; }
      if (pending.length < length) break;
      const section = pending.subarray(0, length);
      pending = pending.subarray(length);
      if (!crcOk(section) || !(section[5] & 1)) continue;
      const payloadEnd = length - 4;
      if (pid === 0 && section[0] === 0) {
        mark('PAT', offset);
        for (let i = 8; i + 4 <= payloadEnd; i += 4) {
          if (section.readUInt16BE(i)) pmtPids.add(section.readUInt16BE(i + 2) & 0x1fff);
        }
      } else if (pid !== 0 && section[0] === 2 && payloadEnd >= 12) {
        mark('PMT', offset);
        for (let i = 12 + (section.readUInt16BE(10) & 0x0fff); i + 5 <= payloadEnd;) {
          if (section[i] === 0x1b) h264Pids.add(section.readUInt16BE(i + 1) & 0x1fff);
          i += 5 + (section.readUInt16BE(i + 3) & 0x0fff);
        }
      }
    }
    sections.set(pid, pending[0] === 0xff ? Buffer.alloc(0) : pending);
  }

  for (let offset = firstSync; offset >= 0 && offset + packetSize <= data.length; offset += packetSize) {
    const packet = data.subarray(offset, offset + packetSize);
    end = offset + packetSize;
    if (packet[0] !== 0x47) { syncErrors++; continue; }
    const pid = packet.readUInt16BE(1) & 0x1fff;
    if (pid === 0x1fff) continue;
    const flags = packet[3];
    const adaptation = Boolean(flags & 0x20);
    const discontinuity = adaptation && packet[4] > 0 && (packet[5] & 0x80);
    if (discontinuity || (packet[1] & 0x80)) {
      previous.delete(pid);
      sections.delete(pid);
      pes.delete(pid);
    }
    if (packet[1] & 0x80) { transportErrors++; continue; }
    if (!(flags & 0x10)) continue;
    const cc = flags & 15;
    const last = previous.get(pid);
    if (last && cc === last.cc && packet.equals(data.subarray(last.offset, last.offset + packetSize))) continue;
    if (last && cc !== ((last.cc + 1) & 15)) {
      continuityErrors++;
      sections.delete(pid);
      pes.delete(pid);
    }
    previous.set(pid, { cc, offset });
    const start = Boolean(packet[1] & 0x40);
    let payload = packet.subarray(adaptation ? 5 + packet[4] : 4);
    if (!payload.length) continue;
    if (pid === 0 || pmtPids.has(pid)) {
      if (start) {
        const pointer = payload[0];
        if (pointer + 1 > payload.length) { sections.delete(pid); continue; }
        if (sections.get(pid)?.length) psi(pid, payload.subarray(1, pointer + 1), offset);
        sections.delete(pid);
        payload = payload.subarray(pointer + 1);
      } else if (!sections.get(pid)?.length) continue;
      psi(pid, payload, offset);
    } else if (h264Pids.has(pid)) {
      let state = pes.get(pid);
      if (start) state = { header: Buffer.alloc(0), zeroes: state?.zeroes ?? 0, nal: false };
      if (!state) continue;
      pes.set(pid, state);
      if (state.header !== null) {
        const header = Buffer.concat([state.header, payload]);
        if (header.length < 9 || header.length < 9 + header[8]) { state.header = header; continue; }
        if (header[0] !== 0 || header[1] !== 0 || header[2] !== 1) { pes.delete(pid); continue; }
        payload = header.subarray(9 + header[8]);
        state.header = null;
      }
      for (const byte of payload) {
        if (state.nal) {
          const name = { 7: 'SPS', 8: 'PPS', 5: 'IDR' }[byte & 31];
          if (name) mark(name, offset);
          if (name === 'IDR' && events.SPS && events.PPS) mark('IDR_after_SPS_PPS', offset);
          state.nal = false;
          state.zeroes = 0;
        } else if (byte === 0) state.zeroes = Math.min(state.zeroes + 1, 2);
        else {
          state.nal = byte === 1 && state.zeroes === 2;
          state.zeroes = 0;
        }
      }
    }
  }
  return { data, report: { file: path.basename(file), bytes: data.length, firstSync, trailingBytes: data.length - end,
    syncErrors, continuityErrors, transportErrors, pmtPids: [...pmtPids], h264Pids: [...h264Pids], events } };
}

function commonRange(left, right) {
  const a = left.data, b = right.data;
  const size = Math.min(8192, a.length, b.length);
  if (!size) return null;
  for (const [base, query, reversed] of [[a, b, false], [b, a, true]]) {
    const start = query.subarray(0, size);
    for (let pos = base.indexOf(start); pos >= 0; pos = base.indexOf(start, pos + 1)) {
      const length = Math.min(base.length - pos, query.length);
      if (base.subarray(pos, pos + length).equals(query.subarray(0, length))) {
        return { left: left.report.file, right: right.report.file, leftOffset: reversed ? 0 : pos,
          rightOffset: reversed ? pos : 0, identicalBytes: length };
      }
    }
  }
  return { left: left.report.file, right: right.report.file, identicalBytes: null };
}

const captures = files.map(inspect);
console.log(JSON.stringify({ captures: captures.map(c => c.report), adjacentByteChecks:
  captures.slice(1).map((right, i) => commonRange(captures[i], right)) }, null, 2));
