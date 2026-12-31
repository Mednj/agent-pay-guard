// Asks the browser for the passkey, then sends its answer as an ordinary form.
'use strict';

// Passkeys need a site name. An IP address is not one.
if (location.hostname === '127.0.0.1') {
  location.replace(location.href.replace('127.0.0.1', 'localhost'));
}

const bytes = text => Uint8Array.from(atob(text.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
const text = buffer => btoa(String.fromCharCode(...new Uint8Array(buffer)))
  .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');

async function ask(url, fields) {
  const response = await fetch(url, {method: 'POST', body: new URLSearchParams(fields)});
  const answer = await response.json();
  if (!response.ok) throw new Error(answer.error);
  return answer;
}

function send(url, fields) {
  const form = document.createElement('form');
  form.method = 'post';
  form.action = url;
  for (const [name, value] of Object.entries(fields)) {
    const input = document.createElement('input');
    input.type = 'hidden';
    input.name = name;
    input.value = value;
    form.append(input);
  }
  document.body.append(form);
  form.submit();
}

async function register(form) {
  const options = await ask('/passkey/challenge', {code: form.elements.code.value});
  const created = await navigator.credentials.create({publicKey: {
    challenge: bytes(options.challenge),
    rp: {id: location.hostname, name: 'Agent Pay Guard'},
    user: {id: bytes(options.user), name: options.name, displayName: options.name},
    pubKeyCredParams: [{type: 'public-key', alg: -7}, {type: 'public-key', alg: -257}],
    authenticatorSelection: {userVerification: 'required', residentKey: 'discouraged'},
    hints: ['client-device'],
    attestation: 'none',
  }});
  send('/passkey', {
    challenge: options.challenge,
    credential: text(created.rawId),
    public_key: text(created.response.getPublicKey()),
    authenticator_data: text(created.response.getAuthenticatorData()),
    client_data: text(created.response.clientDataJSON),
  });
}

async function sign(button) {
  const base = button.dataset.base;
  const action = button.dataset.passkey;
  const options = await ask(base + '/challenge', {action});
  const used = await navigator.credentials.get({publicKey: {
    challenge: bytes(options.challenge),
    rpId: location.hostname,
    allowCredentials: [{type: 'public-key', id: bytes(options.credential)}],
    userVerification: 'required',
  }});
  send(base + '/' + action, {
    challenge: options.challenge,
    authenticator_data: text(used.response.authenticatorData),
    client_data: text(used.response.clientDataJSON),
    signature: text(used.response.signature),
  });
}

function explain(error) {
  const cancelled = error.name === 'NotAllowedError';
  document.getElementById('passkey-alert').textContent =
    cancelled ? 'Cancelled, or no answer in time. Nothing was done.' : error.message;
}

document.addEventListener('click', event => {
  const button = event.target.closest('[data-passkey]');
  if (button) sign(button).catch(explain);
});
document.addEventListener('submit', event => {
  if (event.target.id === 'register') {
    event.preventDefault();
    register(event.target).catch(explain);
  }
});
