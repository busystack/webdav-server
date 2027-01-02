import { chromium, request } from 'playwright';
import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { createHash, randomBytes } from 'node:crypto';
import { spawnSync } from 'node:child_process';

const base = process.env.BUSYSTACK_BROWSER_URL;
assert.match(base, /^https:\/\/localhost:\d+(?:\/team)?$/);
const prefix=new URL(base).pathname.replace(/\/$/, '');
const password = randomBytes(24).toString('hex');
const username = 'local-admin';
const code = readFileSync('/fixture/code', 'utf8').trim();
assert.ok(/^[a-zA-Z0-9_-]{43}$/.test(code));
const browser = await chromium.launch({headless: true});
let stage = 'setup';
const context = await browser.newContext();
const page = await context.newPage();
page.setDefaultTimeout(15000);
page.on('response', response => {
  if (response.status() >= 400) console.log('Browser HTTP status', response.status(), 'during', stage);
});
const click = name => page.getByRole('button', {name, exact: true}).click();
const arrives = path => page.waitForURL(url => url.pathname === prefix + path);
const submit = async (name,path) => Promise.all([arrives(path),click(name)]);
const session = async () => (await context.cookies()).find(cookie => cookie.name === '__Host-WebDAV')?.value;
async function login(enroll,user=username,pass=password) {
  stage = enroll ? 'enrollment' : 'returning sign-in';
  await page.locator('#username').fill(user);
  await page.locator('#password').fill(pass);
  await submit('Sign in','/auth/continue');
  await passkey(enroll);
}
async function passkey(enroll) {
  const first = await session();
  assert.ok(first);
  if (enroll) {
    await click('Create passkey');
    await page.locator('#security-status').filter({hasText: 'Passkey saved.'}).waitFor();
  }
  await Promise.all([page.waitForURL(url => !url.pathname.endsWith('/auth/continue')
    && !url.pathname.endsWith('/login')), click('Verify and continue')]);
  const second = await session();
  assert.ok(second && first !== second);
  await page.getByRole('heading', {name:'My account',exact:true}).waitFor();
  console.log('Passed',stage);
}
async function issue(digest) {
  stage = digest ? 'Digest issuance' : 'Basic issuance';
  const url = digest ? '/credentials/digest' : '/credentials';
  await page.goto(base+'/security/credentials/new');
  const form = page.locator('form[action$="'+url+'"]');
  await form.locator('[name=label]').fill(digest ? 'Browser Digest' : 'Browser Basic');
  await Promise.all([arrives(url), form.locator('button').click()]);
  const pair = await page.locator('section[role=status] code').allTextContents();
  assert.ok(pair.length === 2 && pair.every(v => /^[a-zA-Z0-9._-]+$/.test(v)));
  return pair;
}
// Supply credentials through stdin so process listings and qualification logs remain public-safe.
function dav(pair,digest=false,method='PROPFIND',path='/',content='') {
  stage=(digest?'Digest ':'Basic ')+method;
  const args=['--silent','--show-error','--config','-','--cacert','/fixture/ca.pem',
    '--max-time','30',digest?'--digest':'--basic','-X',method,
    '--write-out',method==='OPTIONS'?'%header{dav}\n%{http_code}':'\n%{http_code}',base+'/dav'+path];
  if (method==='PROPFIND') args.push('-H','Depth: 0');
  if (content) args.push('--data-binary',content,'-H','Content-Type: '+(content.startsWith('<')?'application/xml':content.startsWith('BEGIN:VCARD')?'text/vcard':'application/octet-stream'));
  const result=spawnSync('curl',args,{input:'user = "'+pair.join(':')+'"\n',encoding:'utf8'});
  assert.equal(result.status,0);
  return {status:Number(result.stdout.slice(-3)),body:result.stdout.slice(0,-4)};
}
async function revoke(label) {
  stage='revocation';
  await page.goto(base+'/security/credentials');
  const form=page.locator('form[action$="/revoke"]').filter({hasText:label});
  await form.getByRole('button',{name:'Revoke access'}).click();
  await form.waitFor({state:'detached'});
}
function secret(name) {
  return readFileSync('/fixture/'+name,'utf8').trim();
}

async function provider(link) {
  stage=link?'explicit link':'allowlisted upstream login';
  if(link) {
    // Exercise the second subject without the previous user's provider session.
    // Keep the application's recent passkey proof and its CSRF-protected browser session.
    await context.clearCookies({domain:/^\.?idp\.identity\.test$/});
    await click('Continue to identity linking');
  }
  else {
    await page.goto(base+'/login');
    await page.locator('a[href*="/oauth2/authorization/upstream"]').click();
  }
  stage+=' provider redirect';
  await page.locator('#kc-login').waitFor({timeout:30000});
  assert.equal(new URL(page.url()).hostname,'idp.identity.test');
  stage=link?'link provider form':'provider form';
  await page.locator('#username').fill(link?'realm-link':'realm-browser');
  await page.locator('#password').fill(secret(link?'link-password':'upstream-password'));
  stage=link?'link callback':'provider callback';
  await Promise.all([page.waitForURL(url=>url.origin===new URL(base).origin &&
    url.pathname===prefix+'/auth/continue'),page.locator('#kc-login').click()]);
  stage=link?'link passkey verification':'provider passkey enrollment';
  await passkey(!link);
  assert.equal((await page.goto(base+'/admin')).status(),403);
  await page.goto(base+'/');
}

async function federated() {
  await provider(false);
  const basic=await issue(false);
  const digest=await issue(true);
  assert.ok(basic[0]==='federated-browser');
  assert.equal(dav(basic).status,207);
  assert.equal(dav(digest,true).status,207);
  await resourceLifecycle(basic,digest);
  await revoke('Browser Digest');
  assert.equal(dav(digest,true).status,401);
  if(process.env.PUBLICATION_TEST==='direct'){
    const activeDigest=await issue(true);
    const bearer=await authorizeNativeClient(basic,activeDigest,true);
    const owner=readFileSync('/handoff/replicas','utf8').trim().split('\n');
    writeFileSync('/handoff/writer.json',JSON.stringify({
      owner,basic,digest:activeDigest,bearer
    }),{mode:0o600});
    await page.goto(base+'/');
  }
  writeFileSync('/handoff/verified.json',JSON.stringify(basic),{mode:0o600});
  await submit('Sign out','/login');
  await login(true,'link-me',secret('local-link'));
  const old=await issue(false);
  assert.equal(dav(old).status,207);
  await page.goto(base+'/security');
  await provider(true);
  assert.equal(dav(old).status,401);
  const linked=await issue(false);
  assert.ok(linked[0]==='link-me');
  assert.equal(dav(linked).status,207);
  await revoke('Browser Basic');
  assert.equal(dav(linked).status,401);
  console.log('Passed allowlisted login, realm-role separation, protected linking and revocation');
}

async function unavailable(expired) {
  const pair=JSON.parse(readFileSync('/handoff/verified.json','utf8'));
  assert.equal(dav(pair).status,expired?401:207);
  if(expired) {
    console.log('Passed expiry of upstream freshness');
    return;
  }
  stage='provider unavailable';
  await page.goto(base+'/login');
  await page.locator('#username').fill('link-me');
  await page.locator('#password').fill(secret('local-link'));
  await Promise.all([page.waitForURL(url=>url.pathname.endsWith('/login')&&url.searchParams.has('error')),
    click('Sign in')]);
  await page.goto(base+'/login');
  await login(true,'outage-user',secret('local-outage'));
  const local=await issue(false);
  assert.equal(dav(local).status,207);
  await revoke('Browser Basic');
  assert.equal(dav(local).status,401);
  if(!prefix) await writeBackupFixture(await issue(false),await issue(true));
  console.log('Passed cold start with provider absent, login separation and local MFA');
}

async function addLocalUser(user,password) {
  await page.goto(base+'/');
  const create=page.locator('form[action$="/admin/accounts"]');
  await create.locator('[name=username]').fill(user);
  await create.locator('[name=displayName]').fill(user);
  await create.locator('[name=password]').fill(password);
  await submit('Create account','/admin');
}

try {
  const cdp = await context.newCDPSession(page);
  await cdp.send('WebAuthn.enable');
  await cdp.send('WebAuthn.addVirtualAuthenticator', {options:{
    protocol:'ctap2',transport:'internal',hasResidentKey:true,hasUserVerification:true,
    isUserVerified:true,automaticPresenceSimulation:true}});
  switch(process.env.SCENARIO || 'standalone') {
    case 'federation': await federated(); break;
    case 'outage': await unavailable(false); break;
    case 'recovered': await recovered(); break;
    case 'expired': await unavailable(true); break;
    case 'standalone': await standalone(); break;
    default: throw new Error('Unrecognized scenario');
  }
  async function standalone(){
  assert.equal((await page.goto(base+'/help/setup')).status(),200);
  assert.equal((await page.goto(base+'/setup')).status(),200);
  for (const [key,value] of Object.entries({code,username,password,confirmation:password}))
    await page.locator('#setup-'+key).fill(value);
  await submit('Create administrator account','/login');
  assert.equal(await page.locator('a[href*="/oauth2/authorization/"]').count(),0);
  await login(true);
  await submit('Sign out','/login');
  await login(false);
  stage='administrator controls';
  const form=page.locator('form[action$="/admin/accounts"]');
  await form.locator('[name=username]').fill('new-user');
  await form.locator('[name=displayName]').fill('New account');
  await form.locator('[name=password]').fill(randomBytes(24).toString('hex'));
  await submit('Create account','/admin');
  stage='group administration';
  await page.locator('form[action$="/admin/groups"] [name=name]').fill('Fixture group');
  await click('Create group');
  const group=await page.locator('p[role=status] code').textContent();
  assert.ok(/^[0-9a-f-]{36}$/.test(group));
  for(const operation of ['add','remove']) {
    const form=page.locator('form[action$="/admin/groups/members"]');
    await form.locator('[name=group]').fill(group);
    await form.locator('[name=username]').fill('new-user');
    await form.locator('select').selectOption(operation);
    await Promise.all([page.waitForResponse(r=>r.request().method()==='POST' &&
      r.url().endsWith('/admin/groups/members') && r.status()===302),click('Save membership')]);
    await page.getByText('Membership saved.',{exact:true}).waitFor();
  }
  const disable=page.locator('form[action$="/admin/accounts/disable"]');
  await disable.locator('[name=username]').fill('new-user');
  await disable.locator('[name=confirmed]').check();
  await click('Disable account');
  await page.getByText('Account disabled.',{exact:true}).waitFor();
  const basic=await issue(false);
  const digest=await issue(true);
  stage='authenticated resource access';
  assert.equal(dav([username,password]).status,401);
  assert.equal((await context.request.fetch(base+'/dav/',{method:'PROPFIND',headers:{Depth:'0'}})).status(),401);
  assert.equal(dav(basic).status,207);
  assert.equal(dav(digest,true).status,207);
  await resourceLifecycle(basic,digest);
  await authorizeNativeClient(basic,digest);
  await revoke('Browser Basic');
  assert.equal(dav(basic).status,401);
  assert.equal(dav(digest,true).status,207);
  await revoke('Browser Digest');
  assert.equal(dav(digest,true).status,401);
  // Neon selects the SHA-256 Digest challenge on this HTTPS deployment.
  // The two mechanisms have separate credentials and cannot share a verifier.
  const basicPeer=await issue(false);
  assert.equal(dav(basicPeer).status,207);
  writeFileSync('/handoff/replicas',basicPeer.join('\n')+'\n',{mode:0o600});
  const device=await issue(true);
  assert.equal(dav(device,true).status,207);
  writeFileSync('/handoff/device',device.join('\n')+'\n',{mode:0o600});
  await addLocalUser('link-me',secret('local-link'));
  await addLocalUser('outage-user',secret('local-outage'));
  console.log('Packaged standalone account and DAV workflows passed in Chromium',browser.version());
  }
} catch (error) {
  const location=new URL(page.url());
  const route=['/login','/auth/continue','/security','/'].map(p=>prefix+p).includes(location.pathname)
    ? location.pathname : location.hostname==='idp.identity.test'?'provider':'other';
  console.error('Failed during',stage,route,error.name,error.operator || '',Number.isInteger(error.actual) ? error.actual : '');
  process.exitCode=1;
} finally {
  await browser.close();
}

async function resourceLifecycle(basic,digest) {
  const directory=dav(digest,true,'PROPFIND','/',
    '<propfind xmlns="DAV:"><prop><current-user-principal/></prop></propfind>');
  assert.equal(directory.status,207);
  assert.ok(directory.body.includes(base+'/api/v1/principals/'));
  const content='Sample content for the packaged service';
  assert.equal(dav(basic,false,'MKCOL','/test/').status,201);
  assert.equal(dav(basic,false,'PUT','/test/item',content).status,201);
  for(const [pair,useDigest] of [[basic,false],[digest,true]]) {
    for(const path of ['/test/','/test/item']) {
      // Curl exposes the final response header after any Digest challenge.
      const options=dav(pair,useDigest,'OPTIONS',path);
      assert.equal(options.status,200);
      const expected=['1','2','3','access-control','extended-mkcol'];
      if(path.endsWith('/'))expected.push('sync-collection');
      assert.deepEqual(options.body.split(',').map(v=>v.trim()).sort(),expected.sort());
    }
  }
  const read=dav(digest,true,'GET','/test/item');
  assert.equal(read.status,200);
  assert.ok(read.body===content);
  assert.equal(dav(basic,false,'DELETE','/test/item').status,204);
  assert.equal(dav(digest,true,'GET','/test/item').status,404);
  assert.equal(dav(basic,false,'DELETE','/test/').status,204);
}

// Exercise only this fixture's own newly registered public client. Never log a
// response body, callback URL, session, authorization code or issued credential.
async function authorizeNativeClient(basic, digest, reuseClient=false) {
  const client_id='busy-test';
  const redirect_uri=base+'/native-callback';
  if(!reuseClient) {
    stage='audit view';
    await page.goto(base+'/admin/audit');
    await page.getByRole('heading',{name:'Security events'}).waitFor();
    await page.getByRole('cell',{name:'ACCOUNT_DISABLED', exact:true}).waitFor();
    stage='public client registration';
    await page.goto(base+'/admin/oauth-clients');
    const form=page.locator('form[action$="/admin/oauth-clients"]');
    await form.locator('[name=clientId]').fill(client_id);
    await form.locator('[name=name]').fill('DAV acceptance');
    await form.locator('[name=redirects]').fill(redirect_uri);
    await click('Register application');
    await page.getByText('Application registration saved.',{exact:true}).waitFor();
  }
  const state=randomBytes(32).toString('base64url');
  const code_verifier=randomBytes(48).toString('base64url');
  const code_challenge=createHash('sha256').update(code_verifier).digest('base64url');
  const params=new URLSearchParams({response_type:'code',client_id,redirect_uri,scope:'dav',
    state,code_challenge,code_challenge_method:'S256'});
  stage='local OAuth consent';
  // The native callback is intercepted by the test browser itself.
  await page.route(redirect_uri+'?**',route=>route.fulfill({
    status:200,contentType:'text/plain',body:'Client callback received'}));
  await page.goto(base+'/oauth2/authorize?'+params);
  await page.getByText('DAV resource access',{exact:true}).waitFor();
  await submit('Authorize application','/native-callback');
  const callback=new URL(page.url());
  assert.ok(callback.origin+callback.pathname===redirect_uri);
  assert.ok(callback.searchParams.get('state')===state);
  const code=callback.searchParams.get('code');
  assert.ok(code);
  // Token requests have no browser cookie and no native client secret.
  const client=await request.newContext();
  const exchange=async grant=>{
    const response=await client.post(base+'/oauth2/token',{form:{client_id,...grant}});
    assert.equal(response.status(),200);
    const token=await response.json();
    assert.ok(token.access_token && token.refresh_token && token.token_type.toLowerCase()==='bearer');
    return token;
  };
  const access=async token=>(await client.fetch(base+'/dav/',{method:'PROPFIND',
    headers:{Depth:'0',Authorization:'Bearer '+token.access_token}})).status();
  try {
    stage='S256 code exchange';
    const original=await exchange({grant_type:'authorization_code',redirect_uri,code,code_verifier});
    assert.equal(await access(original),207);
    assert.equal(dav(basic).status,207);
    assert.equal(dav(digest,true).status,207);
    if(reuseClient)return original.access_token;
    stage='local token rotation';
    const current=await exchange({grant_type:'refresh_token',refresh_token:original.refresh_token});
    assert.ok(original.refresh_token!==current.refresh_token && original.access_token!==current.access_token);
    assert.equal(await access(original),401);
    assert.equal(await access(current),207);
    stage='browser grant revocation';
    await page.goto(base+'/oauth-grants');
    const row=page.getByRole('row').filter({hasText:'DAV acceptance'});
    await row.getByRole('link',{name:'Revoke access'}).click();
    await submit('Revoke app access','/oauth-grants');
    assert.equal(await access(current),401);
    assert.equal(dav(basic).status,207);
    assert.equal(dav(digest,true).status,207);
    console.log('Passed administrator audit, S256 consent, Basic/Digest/Bearer coexistence, rotation and revocation');
  } finally {
    await client.dispose();
  }
}

async function writeBackupFixture(oldBasic,oldDigest) {
  if(prefix) return;
  stage='prepare recovery fixture';
  const path='/retained.txt';
  const content='Content created before backup\nÉquipe 雪';
  assert.equal(dav(oldBasic,false,'PUT',path,content).status,201);
  const patch='<propertyupdate xmlns="DAV:"><set><prop><note xmlns="urn:example">retained</note>'
    +'</prop></set></propertyupdate>';
  assert.equal(dav(oldBasic,false,'PROPPATCH',path,patch).status,207);
  assert.ok(dav(oldDigest,true,'GET',path).body===content);
  writeFileSync('/handoff/restore.json',JSON.stringify({path,content,oldBasic,oldDigest}),{mode:0o600});
}

async function recovered() {
  stage='old credentials after restore';
  const {path,content,oldBasic,oldDigest}=JSON.parse(readFileSync('/handoff/restore.json','utf8'));
  const providerPair=JSON.parse(readFileSync('/handoff/verified.json','utf8'));
  assert.equal(dav(oldBasic).status,401);
  assert.equal(dav(oldDigest,true).status,401);
  assert.equal(dav(providerPair).status,401);
  await page.goto(base+'/login');
  await login(true,'outage-user',secret('recovered'));
  const current=await issue(false);
  const digest=await issue(true);
  assert.equal(dav(oldBasic).status,401);
  assert.equal(dav(oldDigest,true).status,401);
  for (const [pair,useDigest] of [[current,false],[digest,true]]) {
    const response=dav(pair,useDigest,'GET',path);
    assert.equal(response.status,200);
    assert.ok(response.body===content);
  }
  const selection='<propfind xmlns="DAV:"><prop><note xmlns="urn:example"/></prop></propfind>';
  const props=dav(current,false,'PROPFIND',path,selection);
  assert.equal(props.status,207);
  assert.ok(props.body.includes('retained'));
  console.log('Passed restored account MFA, original DAV bytes, property and credential invalidation');
  await page.goto(base+'/');
  await submit('Sign out','/login');
  await provider(false);
  const renewed=await issue(false);
  assert.equal(dav(renewed).status,207);
  assert.equal(dav(providerPair).status,401);
  assert.equal(dav(renewed,false,'GET',path).status,404);
  console.log('Passed restored issuer and subject, independent WebAuthn and authorization separation');
}
