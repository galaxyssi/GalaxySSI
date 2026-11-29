// Source contracts only; not Swift compilation, UI or network acceptance.
const assert = require('node:assert/strict');
const cp = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const root = path.resolve(__dirname, '../../..');
const app = 'apps/ios/GalaxySSI/';
const base = 'c6bad3465c673dfb2dcecb23b095185c129c7447';
const clean = value => value.replace(/\r\n/g, '\n');
const changes = new Map([[app + 'GalaxySSIHealthAssistantView.swift', [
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
]], [app + 'GalaxySSIHealthReportCrop.swift', [
  ['    catch { files = []; error = true }', '    catch { files = []; self.error = true }']
]], [app + 'GalaxySSIHealthTrendView.swift', [
  ['    } catch { allowed = false; error = true; atlasLatestReadings = nil; devices = []; resetOrigins() }',
    '    } catch { allowed = false; self.error = true; atlasLatestReadings = nil; devices = []; resetOrigins() }'],
  ['    } catch { allowed = false; error = true; resetOrigins() }',
    '    } catch { allowed = false; self.error = true; resetOrigins() }']
]], [app + 'GalaxySSIWeeklyHealthReport.swift', [
  ['    catch { allowed = false; preview = nil; error = true }', '    catch { allowed = false; preview = nil; self.error = true }'],
  ['    } catch { allowed = false; preview = nil; staleEvidence = false; confirm = false; contributor = nil; error = true }',
    '    } catch { allowed = false; preview = nil; staleEvidence = false; confirm = false; contributor = nil; self.error = true }'],
  ['    } catch { reload(); error = true }', '    } catch { reload(); self.error = true }']
]]]);
function retained(file, source, required = false) {
  for (const [from, to] of changes.get(file) || []) {
    if (required) assert(source.includes(to), 'Required qualified catch: ' + to);
    if (source.includes(to)) {
      assert.equal(source.split(to).length, 2, to);
      source = source.replace(to, from);
    } else assert(source.includes(from), 'Known historical assignment: ' + from);
  }
  const revision = path.join(__dirname, 'check-trend-pinned-revision.cjs');
  if (file.endsWith('/GalaxySSIHealthTrendView.swift') && fs.existsSync(revision))
    source = require(revision).retained(file, source);
  return source;
}
function previous(file) {
  return clean(cp.execFileSync('git', ['show', base + ':' + file], {
    cwd: root, encoding: 'utf8', maxBuffer: 2_000_000
  }));
}
function validate(file, source) {
  assert(changes.has(file));
  source = retained(file, source, true);
  const paper = path.join(__dirname, 'check-photo-paper-hints.cjs');
  if (file.endsWith('/GalaxySSIHealthReportCrop.swift') && fs.existsSync(paper))
    source = require(paper).retained(file, source);
  const bluetooth = path.join(__dirname, 'check-bluetooth-trend-scope.cjs');
  if (file.endsWith('/GalaxySSIHealthTrendView.swift') && fs.existsSync(bluetooth))
    source = require(bluetooth).retained(file, source);
  assert.equal(source, previous(file), 'Only explicit catch qualifiers and exact optional paper/Bluetooth scopes may change: ' + file);
}
module.exports = {retained, validate};
if (require.main === module) {
  let count = 0;
  for (const [file, pairs] of changes) {
    const actual = clean(fs.readFileSync(path.join(root, file), 'utf8'));
    validate(file, actual);
    assert.equal(retained(file, previous(file)), previous(file), 'Historical main is an unchanged comparator');
    for (const [from, to] of pairs) {
      assert.equal(actual.split(to).length, 2);
      assert.throws(() => validate(file, actual.replace(to, from)), assert.AssertionError);
      count += 1;
    }
  }
  assert.equal(count, 12);
  console.log('Health view twelve catch state qualifiers and twelve negative source mutations passed; no native execution.');
}
