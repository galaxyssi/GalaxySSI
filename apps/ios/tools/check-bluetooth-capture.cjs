// Source contracts only; no Swift compilation, XCTest, radio, pairing or rendered UI execution.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path'), cp = require('node:child_process');
const root = path.resolve(__dirname, '../../..'), app = 'apps/ios/GalaxySSI/';
const base = '8e00c1ecf', approved = 'c798cf9c9dc865dae7f2327ec873000b0f9fff62';
const file = app + 'GalaxySSIHealthBluetooth.swift', fixture = 'apps/ios/GalaxySSITests/GalaxySSIHealthBluetoothCaptureTests.swift';
const project = 'apps/ios/GalaxySSI.xcodeproj/project.pbxproj', strings = app + 'zh-Hans.lproj/Localizable.strings';
const clean = text => text.replace(/\r\n/g, '\n'), cache = new Map();
const read = file => clean(fs.readFileSync(path.join(root, file), 'utf8'));
function show(ref, file) {
  const key = ref + ':' + file;
  if (!cache.has(key)) cache.set(key, clean(cp.execFileSync('git', ['show', key], {cwd: root, encoding: 'utf8', maxBuffer: 16e6})));
  return cache.get(key);
}
function between(text, from, to) {
  assert.equal(text.split(from).length, 2, from);
  const a = text.indexOf(from), b = text.indexOf(to, a + from.length);
  assert(b > a, to); return text.slice(a, b);
}
function validate(target, source) {
  assert([file, fixture].includes(target));
  assert.equal(source, show(approved, target), 'Exact reviewed foreground capture or authored regression fixtures');
}
module.exports = {validate};
if (require.main === module) {
  validate(file, read(file)); validate(fixture, read(fixture));
  const source = read(file), receipt = 'struct GalaxySSIHealthBluetoothReceipt:';
  assert.equal(source.split(receipt)[0].replace('import UIKit\n', ''), show(base, file).split(receipt)[0],
    'Retain the exact SFLOAT/flags/unit/clock/slot/status packet decoder');
  const timestamp = read(app + 'GalaxySSIHealthXLSX.swift');
  for (const token of ['matchingPolicy: .strict, repeatedTimePolicy: .first',
    'matchingPolicy: .strict, repeatedTimePolicy: .last', 'return first == last ? first : nil']) assert(timestamp.includes(token));
  const link = show('7df1f66ec2c7ebe17f1c5f9bc2941cf84d35bb54',
    'apps/android/app/src/main/java/com/galaxyssi/chat/HealthBluetoothLink.kt');
  for (const token of ['fun next()', 'capture = UUID.randomUUID().toString()',
    'fun pause() { if (linked()) { cancelTimer(); show(HealthBleState.PAUSED) }', 'timeout(120_000)', 'early?.let']) assert(link.includes(token));
  const android = show('7df1f66ec2c7ebe17f1c5f9bc2941cf84d35bb54',
    'apps/android/app/src/main/java/com/galaxyssi/chat/HealthBluetoothMeasurement.kt');
  for (const token of ['getValidOffsets(it).singleOrNull()', 'it in 1..receivedAt', 'clockMillis ?: receivedAt',
    '"capture:$capture:${packet.fingerprint}"', 'bonded && clockMillis != null']) assert(android.includes(token));
  const pause = between(source, '  func pause() {', '  private func fail(');
  assert(!pause.includes('cancelPeripheralConnection') && !pause.includes('stop()'), 'Pause/next must not tear down the link');
  const subscribed = between(source, '  func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor',
    '  func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor');
  assert(subscribed.indexOf('characteristic.isNotifying') < subscribed.indexOf('ingest(early.data'));
  assert(subscribed.indexOf('guard state == .connecting') < subscribed.indexOf('capture = .init()'));
  const owned = show(approved, project).split('\n').filter(line => line.includes('GalaxySSIHealthBluetoothCaptureTests.swift'));
  assert.equal(owned.length, 4);
  for (const line of owned) assert.equal(read(project).split(line).length, 2);
  const keys = ['pause', 'next', 'paused', 'invalid_packet', 'measurement_time', 'receipt_time_used', 'device_time_used', 'clock_zone', 'pair_required'];
  for (const key of keys) {
    const prefix = '"galaxyssi.health.bluetooth.' + key + '" = ';
    const expected = show(approved, strings).split('\n').find(line => line.startsWith(prefix));
    assert(expected); assert.equal(read(strings).split(expected).length, 2);
  }
  const mutations = [
    ['time.timeIntervalSince1970 > 0, time <= receivedAt', 'true'],
    ['zone: zone, chosenMinute: nil', 'zone: .current, chosenMinute: nil'],
    ['measuredAt: measuredAt, value:', 'measuredAt: receivedAt, value:'],
    ['clockZone == nil || previous.clockZone == nil ||', 'false ||'],
    ['capture == previousCapture &&', ''],
    ['guard phase == .waiting, let packet', 'guard let packet'],
    ['id = UUID(); phase = .waiting', 'phase = .waiting'],
    ['phase = .received', 'phase = .waiting'],
    ['early == nil, (7...19).contains(data.count)', 'true'],
    ['GalaxySSIHealthBluetoothPacket.decode(data) != nil', 'true'],
    ['characteristic?.isNotifying == true, state == .listening, waiting, reading == nil', 'state == .listening'],
    ['guard state == .connecting else { return }', ''],
    ['captureOwner == records.owner', 'true'],
    ['captureDataset == records.isolatedFile', 'true'],
    ['session.stop(); captureOwner = nil; captureDataset = nil; clear()', 'clear()'],
    ['.onChange(of: records.owner) { _ in endCapture() }', ''],
    ['.onChange(of: records.isolatedFile) { _ in endCapture() }', ''],
    ['if $0 != .active { endCapture() }', ''],
    ['expire(after: 120)', 'expire(after: 20)']
  ];
  for (const [from, to] of mutations) {
    assert(source.includes(from), from); assert.throws(() => validate(file, source.replace(from, to)), undefined, from);
  }
  assert.equal((read(fixture).match(/^  func test/gm) || []).length, 7);
  assert.throws(() => validate(fixture, read(fixture).replace('XCTAssertTrue(later.isReplay(of: restored))', '')));
  console.log('Bluetooth foreground capture source contracts passed: Android clock/capture/pause references, 20 rejected mutations; seven Swift methods authored only.');
}
