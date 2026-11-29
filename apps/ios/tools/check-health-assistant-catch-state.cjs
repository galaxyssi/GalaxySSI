// Source contracts only; not Swift compilation, UI or network acceptance.
const assert = require('node:assert/strict');
const cp = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const root = path.resolve(__dirname, '../../..');
const file = 'apps/ios/GalaxySSI/GalaxySSIHealthAssistantView.swift';
const base = 'c6bad3465c673dfb2dcecb23b095185c129c7447';
const clean = value => value.replace(/\r\n/g, '\n');
const previous = clean(cp.execFileSync('git', ['show', base + ':' + file], {
  cwd: root, encoding: 'utf8', maxBuffer: 2_000_000
}));
const changes = [
  ['          catch { error = true }\n        }))', '          catch { self.error = true }\n        }))'],
  ['    } catch GalaxySSIHealthRecords.Failure.stale { stale = true }\n    catch { error = true }',
    '    } catch GalaxySSIHealthRecords.Failure.stale { stale = true }\n    catch { self.error = true }'],
  ['    do { try records.setHealthOnlinePermission(allowed); refreshPermissions() }\n    catch { error = true }',
    '    do { try records.setHealthOnlinePermission(allowed); refreshPermissions() }\n    catch { self.error = true }'],
  ['      clearBackgroundSelection(); error = true', '      clearBackgroundSelection(); self.error = true'],
  ['          guard requestID == id, !Task.isCancelled else { return }\n          error = true',
    '          guard requestID == id, !Task.isCancelled else { return }\n          self.error = true'],
  ['    } catch { error = true }\n  }\n\n  private func authorized(',
    '    } catch { self.error = true }\n  }\n\n  private func authorized(']
];
let expected = previous;
for (const [from, to] of changes) {
  assert.equal(expected.split(from).length, 2, 'Unique catch assignment: ' + from);
  expected = expected.replace(from, to);
}
function validate(source) {
  assert.equal(source, expected, 'Only six catch failure-state qualifiers may change');
}
const actual = clean(fs.readFileSync(path.join(root, file), 'utf8'));
validate(actual);
for (const [from, to] of changes) {
  assert.equal(actual.split(to).length, 2);
  assert.throws(() => validate(actual.replace(to, from)), assert.AssertionError);
}
console.log('Health Assistant six catch state qualifiers and six negative source mutations passed; no native execution.');
