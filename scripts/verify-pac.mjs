import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const path = process.argv[2];
assert.ok(path, 'Pass the PAC file emitted by PacScript.render');

const script = readFileSync(path, 'utf8');
assert.match(script, /^[\x00-\x7f]*$/, 'The generated PAC must use ASCII');
assert.ok(Buffer.byteLength(script, 'ascii') < 4 * 1024, 'The generated PAC must stay below 4 KiB');
assert.equal((script.match(/function FindProxyForURL/g) ?? []).length, 1, 'The generated PAC must define one standard entry point');
assert.equal((script.match(/return "DIRECT"/g) ?? []).length, 1, 'Only the exact setup origin may be direct');
assert.equal((script.match(/return "PROXY /g) ?? []).length, 1, 'External requests must use one proxy result');
assert.doesNotMatch(script, /dnsResolve|https?:\/\//i, 'The generated PAC must not import or resolve remote services');

const context = {};
vm.runInNewContext(script, context, { timeout: 1_000 });
const findProxy = context.FindProxyForURL;
assert.equal(typeof findProxy, 'function', 'The generated PAC must execute in a JavaScript runtime');

const setupOrigin = 'http://192.168.48.1:8081';
const proxy = 'PROXY 192.168.48.1:8080';
assert.equal(findProxy(`${setupOrigin}/`, '192.168.48.1'), 'DIRECT');
assert.equal(findProxy(`${setupOrigin}/help?offline=1`, '192.168.48.1'), 'DIRECT');
assert.equal(findProxy('HTTP://192.168.48.1:8081/', 'different.example'), 'DIRECT');
assert.equal(findProxy('http://192.168.48.1:8082/', '192.168.48.1'), proxy);
assert.equal(findProxy('http://192.168.48.1:8081.evil.example/', '192.168.48.1'), proxy);
assert.equal(findProxy('https://192.168.48.1:8081/', '192.168.48.1'), proxy);
assert.equal(findProxy('http://example.com/resource', 'example.com'), proxy);
assert.equal(findProxy('https://example.com/resource', 'example.com'), proxy);
