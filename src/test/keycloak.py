"""Provision and exercise only the isolated local development realm."""
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import ssl
import sys
import time
import urllib.parse as url
import urllib.request as http
from html.parser import HTMLParser

os.umask(0o077)
work = Path(sys.argv[1]).resolve()
base = 'https://127.0.0.1:8443'
issuer = base + '/realms/goldhealth'
oidc = issuer + '/protocol/openid-connect'
admin = base + '/admin/realms'
redirect = 'http://127.0.0.1:5173/oidc/callback'
context = ssl.create_default_context(cafile=work / 'tls.crt')
roles = ['patient:read', 'patient:search', 'patient:update']
services = {'reader-alpha': 'ALPHA', 'reader-beta': 'BETA'}
def call(endpoint, body=None, bearer=None, method=None):
    headers = {}
    if bearer:
        headers['Authorization'] = 'Bearer ' + bearer
    if body is not None:
        form = endpoint.endswith('/token')
        headers['Content-Type'] = 'application/x-www-form-urlencoded' if form else 'application/json'
        body = (url.urlencode(body) if form else json.dumps(body)).encode()
    with http.urlopen(http.Request(endpoint, body, headers, method=method), context=context, timeout=20) as response:
        data = response.read()
        return json.loads(data) if data else None

def mapper(name, kind, config):
    return dict(name=name, protocol='openid-connect', protocolMapper=kind, config=config)

def client(name, tenant=None):
    mappers = [mapper('api', 'oidc-audience-mapper', {'included.client.audience': 'gh-fhir-core',
                      'access.token.claim': 'true', 'id.token.claim': 'false'})]
    config = {'claim.name': 'tenant_id', 'jsonType.label': 'String', 'access.token.claim': 'true'}
    if tenant:
        mappers.append(mapper('tenant', 'oidc-hardcoded-claim-mapper', dict(config, **{'claim.value': tenant})))
    else:
        mappers.append(mapper('tenant', 'oidc-usermodel-attribute-mapper', dict(config, **{'user.attribute': 'tenant_id'})))
    data = dict(clientId=name, enabled=True, protocol='openid-connect', publicClient=not tenant,
                standardFlowEnabled=not tenant, directAccessGrantsEnabled=False, serviceAccountsEnabled=bool(tenant),
                protocolMappers=mappers)
    if not tenant:
        data.update(redirectUris=[redirect], webOrigins=['http://127.0.0.1:5173'],
                    attributes={'pkce.code.challenge.method': 'S256'})
    return data

def credentials():
    return call(base + '/realms/master/protocol/openid-connect/token',
                dict(grant_type='password', client_id='admin-cli', username='local-admin',
                     password=(work / 'admin.secret').read_text().rstrip('\r\n')))['access_token']

def provision(token):
    password = secrets.token_urlsafe(32)
    (work / 'editor.secret').write_text(password)
    users = [dict(username='editor', enabled=True, emailVerified=True, firstName='Test', lastName='Editor',
                  email='editor@example.invalid', attributes={'tenant_id': ['ALPHA']},
                  credentials=[dict(type='password', value=password, temporary=False)],
                  clientRoles={'gh-fhir-core': roles})]
    users += [dict(username='service-account-' + name, enabled=True, serviceAccountClientId=name,
                   clientRoles={'gh-fhir-core': ['patient:read']}) for name in services]
    clients = [dict(clientId='gh-fhir-core', bearerOnly=True, enabled=True, protocol='openid-connect',
                    standardFlowEnabled=False, directAccessGrantsEnabled=False), client('gh-app')]
    clients += [client(name, tenant) for name, tenant in services.items()]
    call(admin, dict(realm='goldhealth', enabled=True, sslRequired='all', accessTokenLifespan=300,
                     registrationAllowed=False, clients=clients, users=users,
                     roles={'client': {'gh-fhir-core': [dict(name=r) for r in roles]}}), token)

class Login(HTMLParser):
    action = ''
    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        if tag == 'form' and values.get('id') == 'kc-form-login':
            self.action = values['action']

class Callback(http.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if newurl.startswith(redirect + '?'):
            self.params = url.parse_qs(url.urlsplit(newurl).query)
            return http.Request(issuer + '/.well-known/openid-configuration')
        if not newurl.startswith(issuer + '/'):
            raise ValueError('Unexpected redirect')
        return super().redirect_request(req, fp, code, msg, headers, newurl)

def decode(token):
    payload = token.split('.')[1]
    return json.loads(base64.urlsafe_b64decode(payload + '=' * (-len(payload) % 4)))

def login(username='editor'):
    callback = Callback()
    browser = http.build_opener(http.HTTPSHandler(context=context), http.HTTPCookieProcessor(), callback)
    verifier = secrets.token_urlsafe(48)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).decode().rstrip('=')
    state, nonce = secrets.token_urlsafe(20), secrets.token_urlsafe(20)
    query = url.urlencode(dict(response_type='code', client_id='gh-app', redirect_uri=redirect, scope='openid',
                               state=state, nonce=nonce, code_challenge=challenge, code_challenge_method='S256'))
    page = Login()
    page.feed(browser.open(oidc + '/auth?' + query, timeout=15).read().decode())
    assert page.action.startswith(issuer + '/login-actions/')
    browser.open(page.action, url.urlencode(dict(username=username, password=(work / (username + '.secret')).read_text())).encode(), timeout=15)
    assert callback.params['state'] == [state]
    result = call(oidc + '/token', dict(grant_type='authorization_code', client_id='gh-app',
                  code=callback.params['code'][0], code_verifier=verifier, redirect_uri=redirect))
    assert decode(result['id_token'])['nonce'] == nonce
    return result

def save(name, result, client_name, tenant):
    token = result['access_token']
    data = decode(token)
    assert data['iss'] == issuer and data['azp'] == client_name and data['tenant_id'] == tenant
    assert 'gh-fhir-core' in data['aud'] and data['exp'] - data['iat'] == 300
    assert set(data['resource_access']['gh-fhir-core']['roles']) == set(roles if client_name == 'gh-app' else roles[:1])
    (work / name).write_text(token)

def run():
    token = credentials()
    if sys.argv[2] == 'provision':
        provision(token)
    assert call(issuer + '/.well-known/openid-configuration')['issuer'] == issuer
    path = admin + '/goldhealth'
    clients = {c['clientId']: c for c in call(path + '/clients', bearer=token)}
    assert clients['gh-app']['publicClient'] and clients['gh-app']['attributes']['pkce.code.challenge.method'] == 'S256'
    for name in services:
        assert clients[name]['serviceAccountsEnabled'] and not clients[name]['publicClient']
    profile = call(path + '/users/profile', bearer=token)
    if not any(item['name'] == 'tenant_id' for item in profile['attributes']):
        profile['attributes'].append(dict(name='tenant_id', permissions={'view': ['admin'], 'edit': ['admin']}))
        call(path + '/users/profile', profile, token, 'PUT')
    api = clients['gh-fhir-core']['id']
    api_roles = [role for role in call(path + '/clients/' + api + '/roles', bearer=token) if role['name'] in roles]
    for name in ['gh-app', *services]:
        entry = clients[name]
        if entry.get('fullScopeAllowed'):
            entry['fullScopeAllowed'] = False
            endpoint = path + '/clients/' + entry['id']
            call(endpoint, entry, token, 'PUT')
            call(endpoint + '/scope-mappings/clients/' + api, api_roles, token)
    user = call(path + '/users?username=editor&exact=true', bearer=token)[0]
    assignments = path + '/users/' + user['id'] + '/role-mappings/clients/' + api
    extras = [role for role in call(assignments, bearer=token) if role['name'] not in roles]
    if extras:
        call(assignments, extras, token, 'DELETE')
    def tenant(value):
        user['attributes'] = {'tenant_id': [value]}
        call(path + '/users/' + user['id'], user, token, 'PUT')
    tenant('ALPHA')
    alpha = login()
    save('alpha.jwt', alpha, 'gh-app', 'ALPHA')
    (work / 'id.jwt').write_text(alpha['id_token'])
    tenant('BETA')
    save('beta.jwt', login(), 'gh-app', 'BETA')
    for name, value in services.items():
        secret = call(path + '/clients/' + clients[name]['id'] + '/client-secret', bearer=token)['value']
        result = call(oidc + '/token', dict(grant_type='client_credentials', client_id=name, client_secret=secret))
        save(name + '.jwt', result, name, value)
    tenant('ALPHA')
    endpoint = path + '/clients/' + clients['gh-app']['id'] + '/protocol-mappers/models/'
    audience = next(m for m in clients['gh-app']['protocolMappers'] if m['name'] == 'api')
    original = audience['config']['included.client.audience']
    audience['config']['included.client.audience'] = 'gh-app'
    call(endpoint + audience['id'], audience, token, 'PUT')
    assignments = path + '/users/' + user['id'] + '/role-mappings/clients/' + api
    call(assignments, api_roles, token, 'DELETE')
    try:
        invalid = login()['access_token']
        assert 'gh-fhir-core' not in decode(invalid)['aud']
        (work / 'wrong-audience.jwt').write_text(invalid)
    finally:
        call(assignments, api_roles, token)
        audience['config']['included.client.audience'] = original
        call(endpoint + audience['id'], audience, token, 'PUT')
    print('Verified realm, PKCE and two client credentials:', issuer)

def rotate():
    token = credentials()
    path = admin + '/goldhealth'
    call(path + '/components', dict(name='rotation-' + secrets.token_hex(4), parentId=call(path, bearer=token)['id'],
         providerType='org.keycloak.keys.KeyProvider', providerId='rsa-generated',
         config={'priority': [str(1000 + int(time.time()))], 'enabled': ['true'], 'active': ['true'],
                 'algorithm': ['RS256'], 'keySize': ['2048']}), token)
    save('rotated.jwt', login(), 'gh-app', 'ALPHA')

if __name__ == '__main__':
    if sys.argv[2] not in ('provision', 'refresh', 'rotate'):
        raise ValueError('Unknown fixture operation')
    if sys.argv[2] == 'rotate':
        rotate()
    else:
        run()
