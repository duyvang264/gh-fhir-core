"""Create synthetic gh-app personas in the loopback Keycloak realm only."""
import json
import secrets
import sys
import keycloak as kc

all_roles = ['patient:' + role for role in ('create', 'read', 'search', 'update', 'delete', 'deactivate',
                                            'read-history', 'read-sensitive', 'update-sensitive', 'read-audit')]
personas = {'alpha-admin': ('ALPHA', all_roles), 'beta-admin': ('BETA', all_roles),
            'alpha-editor': ('ALPHA', kc.roles), 'alpha-auditor': ('ALPHA', ['patient:read-audit'])}

def setup():
    admin = kc.credentials()
    path = kc.admin + '/goldhealth'
    clients = {client['clientId']: client for client in kc.call(path + '/clients', bearer=admin)}
    api = clients['gh-fhir-core']['id']
    role_url = path + '/clients/' + api + '/roles'
    existing = {role['name'] for role in kc.call(role_url, bearer=admin)}
    for name in all_roles:
        if name not in existing:
            kc.call(role_url, {'name': name}, admin)
    roles = {r['name']: r for r in kc.call(role_url, bearer=admin)}
    scope = path + '/clients/' + clients['gh-app']['id'] + '/scope-mappings/clients/' + api
    kc.call(scope, list(roles.values()), admin)
    accounts = []
    for username, (tenant, permissions) in personas.items():
        users = kc.call(path + '/users?username=' + username + '&exact=true', bearer=admin)
        secret_file = kc.work / (username + '.secret')
        if not users:
            password = secrets.token_urlsafe(32)
            secret_file.write_text(password)
            kc.call(path + '/users', dict(username=username, enabled=True, firstName='Synthetic', lastName='Test',
                    email=username + '@example.invalid', emailVerified=True, attributes={'tenant_id': [tenant]},
                    credentials=[dict(type='password', value=password, temporary=False)]), admin)
            users = kc.call(path + '/users?username=' + username + '&exact=true', bearer=admin)
        user = users[0]
        assert user['attributes']['tenant_id'] == [tenant]
        kc.call(path + '/users/' + user['id'] + '/role-mappings/clients/' + api, [roles[r] for r in permissions], admin)
        accounts.append(dict(subject=user['id'], client='gh-app', tenant=tenant, permissions=permissions))
    for name, tenant in kc.services.items():
        account = kc.call(path + '/clients/' + clients[name]['id'] + '/service-account-user', bearer=admin)
        accounts.append(dict(subject=account['id'], client=name, tenant=tenant, permissions=['patient:read']))
    (kc.work / 'memberships.json').write_text(json.dumps(accounts))

def tokens():
    for name, (tenant, permissions) in personas.items():
        token = kc.login(name)['access_token']
        claims = kc.decode(token)
        assert claims['iss'] == kc.issuer and claims['azp'] == 'gh-app' and claims['tenant_id'] == tenant
        assert 'gh-fhir-core' in claims['aud'] and set(claims['resource_access']['gh-fhir-core']['roles']) == set(permissions)
        (kc.work / (name + '.jwt')).write_text(token)
    for name in kc.services:
        secret = kc.call(kc.admin + '/goldhealth/clients?clientId=' + name, bearer=kc.credentials())[0]
        password = kc.call(kc.admin + '/goldhealth/clients/' + secret['id'] + '/client-secret',
                           bearer=kc.credentials())['value']
        result = kc.call(kc.oidc + '/token', dict(grant_type='client_credentials', client_id=name, client_secret=password))
        kc.save(name + '.jwt', result, name, kc.services[name])
    print('Verified four gh-app personas and two dedicated service registrations')

if __name__ == '__main__':
    if len(sys.argv) > 2 and sys.argv[2] == 'setup':
        setup()
    tokens()
