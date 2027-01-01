"""Local HTTPS integration checks using PKCE tokens from the isolated development realm."""
import json
import sys
import urllib.error
import urllib.request
import keycloak as kc

base = 'https://127.0.0.1:8444'
rest = '/api/v1/patients'
fhir = '/fhir/Patient'

def call(path, status, method='GET', data=None, token='alpha-admin', **headers):
    if token:
        headers['Authorization'] = 'Bearer ' + (kc.work / (token + '.jwt')).read_text()
    headers['Accept'] = 'application/fhir+json' if path.startswith('/fhir') else 'application/json'
    if data is not None and not isinstance(data, bytes):
        headers['Content-Type'] = headers['Accept']
        data = json.dumps(data).encode()
    request = urllib.request.Request(base + path, data, headers, method=method)
    try:
        response = urllib.request.urlopen(request, context=kc.context, timeout=25)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        raw = response.read()
        body = json.loads(raw) if raw else None
        if response.status != status:
            print('Unexpected status', method, path.split('?')[0].split('/')[1:3], response.status, 'expected', status,
                  'issue', (body or {}).get('issue', [{}])[0].get('code') if isinstance(body, dict) else None)
            raise AssertionError('HTTP contract ' + str(response.status))
        if status >= 400:
            assert response.headers.get('X-Request-Id')
            if path.startswith('/fhir'):
                assert body['resourceType'] == 'OperationOutcome' and body['issue']
                assert response.headers.get_content_type() == 'application/fhir+json'
            else:
                assert body['status'] == status and body['errors']
                assert response.headers.get_content_type() == 'application/problem+json'
        return body, response.headers

def run():
    call(rest, 401, token=None)
    for path in (rest, fhir):
        call(path, 401, token='id')
        call(path, 401, token='wrong-audience')
        call(path, 403, token='alpha-auditor')
    call(fhir, 401, token=None)

    _, cors = call(rest, 200, 'OPTIONS', token=None, Origin='http://127.0.0.1:5173',
         **{'Access-Control-Request-Method':'POST','Access-Control-Request-Headers':'authorization,content-type'})
    assert cors['Access-Control-Allow-Origin'] == 'http://127.0.0.1:5173'
    metadata, _ = call('/fhir/metadata', 200)
    assert [r['type'] for r in metadata['rest'][0]['resource']] == ['Patient']
    call('/fhir/Organization', 404)
    call(rest, 400, 'POST', {'names': []})
    call(rest, 403, 'POST', {'names': [{'family': 'Test'}]}, token='alpha-editor')
    patient, headers = call(rest, 201, 'POST', {'names':[{'family':'Synthetic', 'given':['Alpha']}],
                                               'gender':'female','birthDate':'1990-01'})
    id = patient['id']
    assert headers['ETag'] == 'W/"1"' and patient['version'] == 1
    assert patient['identifiers'][0]['value'].startswith('MRN-')
    print('Verified REST create, CORS, authorization and metadata')
    snapshot, _ = call(fhir + '/' + id, 200)
    assert snapshot['id'] == id and snapshot['name'][0]['family'] == 'Synthetic'
    call(rest + '/' + id, 404, token='beta-admin')
    call(rest + '/' + id, 200, token='reader-alpha')
    call(rest + '/' + id, 404, token='reader-beta')
    call(rest, 403, token='reader-alpha')
    call(fhir + '/' + id, 200, token='reader-alpha')
    call(fhir + '/' + id, 404, token='reader-beta')
    call(rest + '/' + id, 304, **{'If-None-Match':'W/"1"'})
    call(rest + '/' + id, 400, 'PUT', {'names':[{'family':'NoVersion'}]})
    call(fhir + '/' + id, 404, token='beta-admin')
    listing, _ = call(rest + '?page=0&size=20&sort=family,asc&sort=given,asc', 200)
    assert listing['page']['totalElements'] >= 1
    call(rest + '?q=Sy', 403, token='alpha-editor')
    call(rest + '?identifier=MRN-00000001', 403, token='alpha-editor')
    updated, _ = call(rest + '/' + id, 200, 'PUT', {'names':[{'family':'Corrected'}]}, token='alpha-editor',
                      **{'If-Match':'W/"1"'})
    assert updated['version'] == 2
    conflict, _ = call(rest + '/' + id, 409, 'PUT', {'names':[{'family':'Stale'}]}, **{'If-Match':'W/"1"'})
    assert conflict['errors'][0]['code'] == 'GH-PAT-004'
    latest, _ = call(fhir + '/' + id, 200)
    latest['name'][0]['family'] = 'FHIRUpdated'
    call(fhir + '/' + id, 200, 'PUT', latest, **{'If-Match':'W/"2"'})
    stale, _ = call(fhir + '/' + id, 412, 'PUT', latest, **{'If-Match':'W/"2"'})
    assert stale['issue'][0]['code'] == 'conflict'
    assert call(rest + '/' + id, 200)[0]['names'][0]['family'] == 'FHIRUpdated'
    call(fhir + '/' + id + '/_history/1', 200)
    call(fhir + '/' + id + '/_history/1', 403, token='alpha-editor')
    call(fhir + '/' + id + '/_history', 200)
    call(fhir + '?family=FHIRUpdated&_count=1', 200)
    call(fhir + '?identifier=MRN-00000001', 403, token='alpha-editor')
    result, _ = call(fhir + '/_search', 200, 'POST', b'family=FHIRUpdated',
                     **{'Content-Type':'application/x-www-form-urlencoded'})
    assert result['total'] == 1
    call(fhir + '/_search', 403, 'POST', b'identifier=MRN-00000001', token='alpha-editor',
         **{'Content-Type':'application/x-www-form-urlencoded'})
    call(fhir + '/_history', 404)
    call(fhir + '/$everything', 404)
    call(fhir + '?gh-q=Sy', 400)
    call(rest + '?unknown=1', 400)
    assert call(fhir + '?_count=0', 200)[0]['total'] == 1
    assert call(fhir + '?_count=0', 200, token='beta-admin')[0]['total'] == 0
    valid, _ = call(fhir + '/$validate', 200, 'POST', {'resourceType':'Patient','name':[{'family':'Synthetic'}]})
    assert valid['resourceType'] == 'OperationOutcome'
    call(fhir + '/$validate', 403, 'POST', {'resourceType':'Patient','name':[{'family':'Synthetic'}]}, token='alpha-editor')
    call(fhir + '/' + id + '/$validate', 200, 'POST', {'resourceType':'Parameters','parameter':[
        {'name':'mode','valueCode':'update'}, {'name':'resource','resource':call(fhir + '/' + id, 200)[0]}]})
    invalid, _ = call(fhir + '/$validate', 200, 'POST', {'resourceType':'Patient','name':[{'family':'Synthetic'}],
                                                           'managingOrganization':{'reference':'Organization/123'}})
    assert invalid['issue'][0]['details']['coding'][0]['code'] == 'GH-PAT-054'
    assert call(fhir + '?_count=0', 200)[0]['total'] == 1
    print('Verified bidirectional read and update, history and validation')
    second, _ = call(fhir, 201, 'POST', {'resourceType':'Patient','name':[{'family':'FhirCreate'}]})
    call(rest + '/' + second['id'], 200)
    if __import__('os').environ.get('GH_VERIFY_PROXY') == '1':
        for path in (rest, fhir):
            headers = {'Authorization':'Bearer ' + (kc.work / 'alpha-admin.jwt').read_text()}
            request = urllib.request.Request('http://127.0.0.1:5173' + path + '/' + second['id'], headers=headers)
            with urllib.request.urlopen(request, timeout=20) as response:
                assert json.loads(response.read())['id'] == second['id']
        print('Verified same-origin frontend proxy for both paths')
    page, _ = call(fhir + '?_count=1', 200)
    assert page['total'] == 2 and len(page['entry']) == 1
    link = next(l['url'] for l in page['link'] if l['relation'] == 'next')
    assert link.startswith((base + '/fhir/', base + '/fhir?')), link.split('?')[0]
    call(link[len(base):], 403, token='beta-admin')
    next_page, _ = call(link[len(base):], 200)
    assert next_page['entry'][0]['resource']['id'] != page['entry'][0]['resource']['id']
    call(rest + '/' + id + '/deactivate', 200, 'POST', **{'If-Match':'W/"3"'})
    call(rest + '/' + id + '/activate', 200, 'POST', **{'If-Match':'W/"4"'})
    call(rest + '/' + id, 204, 'DELETE', **{'If-Match':'W/"5"'})
    call(rest + '/' + id, 404)
    call(fhir + '/' + id, 410)
    call(fhir + '/' + id + '/_history/1', 200)
    deleted_history, _ = call(fhir + '/' + id + '/_history', 200)
    assert deleted_history['entry'][0]['request']['method'] == 'DELETE', [(e.get('request',{}).get('method'), e.get('resource',{}).get('meta',{}).get('versionId')) for e in deleted_history['entry']]
    events, _ = call(rest + '/' + id + '/audit', 200, token='alpha-auditor')
    assert all(event['timestamp'] and event['action'] for event in events)
    assert {'create','update','activate','deactivate','delete','read','search'} <= {event['action'] for event in events}
    call(rest + '/' + id + '/audit', 404, token='beta-admin')
    call(rest + '/' + id + '/audit', 403, token='alpha-editor')
    print('Verified lifecycle, deletion and audit')

if __name__ == '__main__':
    if len(sys.argv) == 2:
        run()
    elif sys.argv[2] == 'revoked':
        for path in (rest, fhir):
            call(path, 403, token='alpha-editor')
    elif sys.argv[2] == 'audit-failure':
        for path in (rest, fhir):
            call(path, 500)
        call(rest, 500, 'POST', {'names':[{'family':'Blocked'}]})
