"""Local HTTPS integration checks using PKCE tokens from the isolated development realm."""
import json
import os
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
import sys
import urllib.error
import urllib.request
import keycloak as kc

base = 'https://127.0.0.1:' + os.getenv('GH_LIVE_PORT', '8444')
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
        if response.status not in (status if isinstance(status, tuple) else (status,)):
            print('Unexpected status', method, path.split('?')[0].split('/')[1:3], response.status, 'expected', status,
                  'line', sys._getframe(1).f_lineno,
                  file=sys.stderr)
            raise AssertionError('HTTP contract ' + str(response.status))
        if response.status >= 400:
            assert response.headers.get('X-Request-Id')
            if path.startswith('/fhir'):
                assert body['resourceType'] == 'OperationOutcome' and body['issue']
                assert response.headers.get_content_type() == 'application/fhir+json'
                if response.status == 412:
                    assert body['issue'][0]['details']['coding'][0]['code'] == 'GH-PAT-004'
            else:
                assert body['status'] == response.status and body['errors']
                assert response.headers.get_content_type() == 'application/problem+json'
                if response.status == 409:
                    assert body['errors'][0]['code'] == 'GH-PAT-004'
        return body, response.headers

def capability():
    cs, _ = call('/fhir/metadata', 200)
    assert cs['fhirVersion'] == '4.0.1' and set(cs['format']) == {'application/fhir+json', 'json'}
    server, = cs['rest']
    assert server['mode'] == 'server' and not server.get('interaction') and not server.get('operation')
    assert any(c['code'] == 'OAuth' and c['system'].endswith('/restful-security-service')
               for service in server['security']['service'] for c in service['coding'])
    p, = server['resource']
    assert p['type'] == 'Patient' and p['versioning'] == 'versioned-update' and p['readHistory']
    assert not any(p[k] for k in ('updateCreate','conditionalCreate','conditionalUpdate'))
    assert p['conditionalDelete'] == 'not-supported'
    assert set(p['referencePolicy']) == {'literal','local','enforced'}
    assert not p.get('searchInclude') and not p.get('searchRevInclude')
    assert {i['code'] for i in p['interaction']} == {'create','read','vread','update','delete','search-type','history-instance'}
    assert [op['name'] for op in p['operation']] == ['validate']
    assert {s['name'] for s in p['searchParam']} == set('''_id _lastUpdated active address address-city
        address-country address-postalcode address-state address-use birthdate death-date deceased email
        family gender given identifier language name phone telecom'''.split())
    call('/fhir/metadata', 401, token=None)
    print('Verified Patient CapabilityStatement')

def contract():
    payload = {'resourceType':'Patient','name':[{'family':'ContractProbe'}], 'gender':'female',
               'birthDate':'1999-03','multipleBirthInteger':2, 'id':'ignored'}
    for query in ('family:exact=ContractProbe', 'family:contains=tractP', 'gender:not=male',
                  'birthdate=ge1999', 'birthdate=lt2000', '_summary=count', '_elements=name',
                  '_sort=-family,given', '_total=accurate'):
        bundle, _ = call(fhir+'?'+query, 200)
        if query == '_summary=count':
            assert bundle['total'] == 1 and not bundle.get('entry')
    call(fhir+'?unknown=1', 400, Prefer='handling=strict')
    warning, _ = call(fhir+'?unknown=1', 200, Prefer='handling=lenient')
    assert {e['search']['mode'] for e in warning['entry']} == {'match','outcome'}
    for query in ('_include=Patient:link','_revinclude=Patient:link','organization.name=Test','_sort=gender'):
        call(fhir+'?'+query, 400)
    call(fhir, 400, 'POST', payload, **{'If-None-Exist':'family=ContractProbe'})
    call(fhir+'?family=ContractProbe', 404, 'PUT', payload)
    call(fhir+'?family=ContractProbe', 404, 'DELETE')
    call(fhir, 415, 'POST', b'<Patient/>', **{'Content-Type':'application/fhir+xml'})
    call(fhir+'?_format=xml', 415)
    assert call(fhir+'?family=ContractProbe', 200)[0]['total'] == 0
    for pref in ('minimal','OperationOutcome','representation'):
        result, headers = call(fhir, 201, 'POST', payload, Prefer='return='+pref)
        assert headers['ETag']=='W/"1"' and headers['Last-Modified']
        id = headers['Location'].split('/Patient/')[1].split('/')[0]
        assert id != 'ignored' and headers['Location'].endswith('/_history/1')
        if pref == 'minimal':
            assert result is None
        elif pref == 'OperationOutcome':
            assert result['resourceType'] == 'OperationOutcome'
        else:
            assert result['id'] == id
        path = fhir+'/'+id
        stored, _ = call(path,200)
        assert stored['active'] and stored['multipleBirthInteger']==2
        call(path,304,**{'If-None-Match':'W/"1"'})
        call(path,400,'PUT',stored)
        call(path,400,'PUT',dict(stored,id='different'),**{'If-Match':'W/"1"'})
        call(path,400,'DELETE')
        call(path,403,'PUT',stored,token='alpha-editor',**{'If-Match':'W/"1"'})
        call(path,404,'PUT',stored,token='beta-admin',**{'If-Match':'W/"1"'})
        call(path,404,'DELETE',token='beta-admin',**{'If-Match':'W/"1"'})
        call(path+'/_history',404,token='beta-admin')
        call(path+'/_history/1',404,token='beta-admin')
        call(rest+'/'+id,200,'PUT',{'names':[{'family':'UpdatedProbe'}],'version':1},token='alpha-editor')
        updated, _ = call(path,200)
        assert updated['multipleBirthInteger']==2 and updated['identifier']==stored['identifier']
        assert 'multipleBirthInteger' not in call(path,200,token='alpha-editor')[0]
        call(path,204,'DELETE',**{'If-Match':'W/"2"'})
        call(path,410,'DELETE',**{'If-Match':'W/"2"'})
        call(path,410,'PUT',updated,**{'If-Match':'W/"2"'})
        call(rest+'/'+id,404,'PUT',{'names':[{'family':'Probe'}],'version':2})
        call(path+'/_history/1',200)
    print('Verified preferences, protected round trips and blocked writes')

def validation_and_duplicates():
    external = {'system':'https://example.invalid/identifier','value':'SyntheticExternal'}
    draft = {'names':[{'family':'ValidationFixture'}], 'identifiers':[external]}
    resource = {'resourceType':'Patient','name':draft['names'],'identifier':[external]}
    for path, body in ((rest, draft),(fhir,resource)):
        call(path,400,'POST',dict(body,gender='bad',birthDate='2099-01-01'))
        call(path,422 if path==fhir else 400,'POST',
             dict(body,modifierExtension=[{'url':'https://example.invalid/mod','valueBoolean':True}]))
        call(path,403,'POST',dict(body,gender='bad'),token='alpha-editor')
        reserved = dict(external,system='https://example.org/id/mrn/issuer-a')
        call(path,422 if path==fhir else 400,'POST',
             dict(body,identifier=[reserved]) if path==fhir else dict(body,identifiers=[reserved]))
    for ref, status in [('Patient/1',400),('Organization/1',422)]:
        detail, _ = call(fhir,status,'POST',dict(resource,managingOrganization={'reference':ref}))
        if status==422:
            assert detail['issue'][0]['details']['coding'][0]['code']=='GH-PAT-054'
    for kind in ('Practitioner','PractitionerRole','Organization','RelatedPerson','Person'):
        call('/fhir/'+kind,404)
        call('/fhir/'+kind,404,'POST',{'resourceType':kind})
        reference = {'reference':kind+'/1'}
        if kind in ('RelatedPerson','Person'):
            linked = dict(resource,link=[{'other':reference,'type':'seealso'}])
            call(fhir,422 if kind=='RelatedPerson' else 400,'POST',linked)
        else:
            call(fhir,422,'POST',dict(resource,generalPractitioner=[reference]))
        call(rest,400,'POST',dict(draft,managingOrganization=reference))
    call(fhir,422,'POST',dict(resource,contact=[{'organization':{'display':'Synthetic'}}]))
    call(fhir,422,'POST',dict(resource,identifier=[dict(external,assigner={'reference':'Organization/1'})]))
    call(rest,422,'POST',dict(draft,contacts=[{'organization':{'reference':'Organization/1'}}]))
    call(rest,422,'POST',dict(draft,identifiers=[dict(external,assigner={'reference':'Organization/1'})]))
    assert call(rest+'?family=ValidationFixture',200)[0]['page']['totalElements']==0
    first, _ = call(rest,201,'POST',draft)
    assert not any(w['code']=='GH-PAT-024' for w in first['warnings'])
    other, _ = call(rest,201,'POST',draft,token='beta-admin')
    assert not any(w['code']=='GH-PAT-024' for w in other['warnings'])
    second, _ = call(rest,201,'POST',draft)
    assert any(w['code']=='GH-PAT-024' for w in second['warnings'])
    warning, _ = call(fhir,201,'POST',resource,Prefer='return=OperationOutcome')
    assert any(c['code']=='GH-PAT-024' for issue in warning['issue']
               for c in issue.get('details',{}).get('coding',[]))
    assert call(rest+'?family=ValidationFixture',200,token='beta-admin')[0]['page']['totalElements']==1
    print('Verified validation order, reference gates and scoped duplicate warnings')

def negative_routes():
    missing = '00000000-0000-4000-8000-000000000001'
    match = {'If-Match':'W/"1"'}
    draft = {'names':[{'family':'Synthetic'}]}
    resource = {'resourceType':'Patient','id':missing,'active':True,'name':draft['names']}
    call(rest+'/invalid',400)
    call(rest+'/invalid',403,token='alpha-auditor')
    for path,body in ((rest,draft),(fhir,resource)):
        call(path+'/'+missing,404,'PUT',body,**match)
        call(path+'/'+missing,404,'DELETE',**match)
        call(path+'/'+missing,403,'DELETE',token='alpha-editor',**match)
        call(path+'/'+missing,403,'PUT',body,token='alpha-auditor',**match)
        call(path,403,'POST',body,token='alpha-editor')
        call(path,403,token='reader-alpha')
        call(path,400,'POST',b'{',**{'Content-Type':'application/fhir+json' if path==fhir else 'application/json'})
    for query in ('size=101','page=-1','sort=unknown','q=X','active=maybe','birthDate=2001-02-29'):
        call(rest+'?'+query,400)
    call(fhir+'?identifier:of-type=system%7CMR%7Cnumber',403,token='alpha-editor')
    call(fhir+'?identifier:not=number',403,token='alpha-editor')
    call(fhir+'?unknown=1',403,token='alpha-auditor')
    call(fhir+'?unknown=1',200)
    for control in ('_summary=count','_elements=name','_count=0','_format=json','_pretty=true',
                    '_format=application%2Fjson','_format=application%2Ffhir%2Bjson','_count=101',
                    '_sort=_id','_total=none','_total=estimate','_total=accurate','_summary=true',
                    '_summary=data','_summary=false','_summary=text'):
        result, _ = call(fhir+'?family=FhirCreate&'+control,200)
        if control in ('_summary=count','_count=0'):
            assert result['total']==1 and not result.get('entry')
        elif control=='_elements=name':
            assert 'name' in result['entry'][0]['resource'] and 'identifier' not in result['entry'][0]['resource']
    admin, _ = call(fhir,201,'POST',dict(resource,active=False,contact=[{'name':{'family':'SyntheticContact'}}],
            identifier=[{'system':'https://example.invalid/national-id','value':'TestProtected','type':{'coding':[
                {'system':'http://terminology.hl7.org/CodeSystem/v2-0203','code':'NI'}]}}]))
    key = '/'+admin['id']
    for endpoint in (rest,fhir):
        read, _ = call(endpoint+key,200,token='alpha-editor')
        assert 'TestProtected' not in json.dumps(read) and 'SyntheticContact' not in json.dumps(read)
        call(endpoint+key,404,token='reader-beta')
        call(endpoint+key,200,token='reader-alpha')
    call(rest+key+'/activate',403,'POST',token='alpha-editor',**match)
    call(rest+key,403,'PUT',dict(draft,contacts=[]),token='alpha-editor',**match)
    call(fhir+key,403,'PUT',dict(admin,active=True),token='alpha-editor',**match)
    call(rest+key,200,'PUT',draft,token='alpha-editor',**match)
    saved, _ = call(fhir+key,200)
    assert not saved['active'] and saved['identifier']==admin['identifier'] and saved['contact']==admin['contact']
    call(fhir+key,200,'PUT',dict(saved,active=True),**{'If-Match':'W/"2"'})
    call(rest+key+'/activate',200,'POST',**{'If-Match':'W/"3"'})
    assert call(rest+key,200)[0]['version']==3
    incomplete = dict(saved,active=True)
    del incomplete['identifier']
    call(fhir+key,422,'PUT',incomplete,**{'If-Match':'W/"3"'})
    call(rest+key,400,'PUT',dict(draft,version=2),**{'If-Match':'W/"3"'})
    print('Verified negative authorization, malformed requests and search controls')

def race(*actions):
    barrier = Barrier(len(actions), timeout=10)
    def perform(action):
        barrier.wait()
        return action()
    with ThreadPoolExecutor(max_workers=len(actions)) as pool:
        return list(pool.map(perform, actions))

def concurrent_writes():
    def create(index):
        token = 'alpha-admin' if index % 2 == 0 else 'beta-admin'
        name = [{'family':'AllocationRace'}]
        if index % 4 < 2:
            saved, _ = call(rest,201,'POST',{'names':name},token=token)
            mrn = saved['identifiers'][0]
        else:
            saved, _ = call(fhir,201,'POST',{'resourceType':'Patient','name':name},token=token)
            mrn = saved['identifier'][0]
        return token, saved['id'], mrn['value']
    created = race(*(lambda index=index: create(index) for index in range(8)))
    for token in ('alpha-admin','beta-admin'):
        own = [(id, number) for actor,id,number in created if actor==token]
        assert len({number for _,number in own})==4
        assert call(rest+'?family=AllocationRace',200,token=token)[0]['page']['totalElements']==4
        assert call(fhir+'?family=AllocationRace',200,token=token)[0]['total']==4
        for actor,id,_ in created:
            if actor!=token:
                for path in (rest,fhir):
                    call(path+'/'+id,404,token=token)
        for id,number in own:
            assert call(rest+'/'+id,200,token=token)[0]['identifiers'][0]['value']==number
        call(rest+'/'+own[0][0],204,'DELETE',token=token,**{'If-Match':'W/"1"'})
        replacement = create(0 if token=='alpha-admin' else 1)
        assert replacement[2] not in {number for _,number in own}

    for deleting in (False,True):
        initial, _ = call(fhir,201,'POST',{'resourceType':'Patient','name':[{'family':'Concurrent',
            '_family':{'extension':[{'url':'https://example.invalid/family','valueString':'Preserved'}]}}],
            'multipleBirthInteger':2,'contact':[{'name':{'family':'Protected'}}]})
        key = '/'+initial['id']
        original = initial['identifier']
        headers = {'If-Match':'W/"1"'}
        if deleting:
            def left():
                return call(rest+key,(204,409,404),'DELETE',**headers)
            def right():
                return call(fhir+key,(204,412,410),'DELETE',**headers)
        else:
            def left():
                return call(rest+key,(200,409),'PUT',{'names':[{'family':'RestRace'}]},token='alpha-editor',**headers)
            def right():
                modified = dict(initial,name=[dict(initial['name'][0],family='FhirRace')])
                return call(fhir+key,(200,412),'PUT',modified,**headers)
        results = race(left,right)
        assert sum(body is None if deleting else 'id' in body for body,_ in results)==1
        history, _ = call(fhir+key+'/_history',200)
        assert history['total']==2
        if deleting:
            call(fhir+key,410)
            call(rest+key,404)
            assert history['entry'][0]['request']['method']=='DELETE'
        else:
            current, _ = call(fhir+key,200)
            assert current['meta']['versionId']=='2' and current['identifier']==original
            assert current['multipleBirthInteger']==2 and current['contact']==initial['contact']
            assert current['name'][0]['_family']==initial['name'][0]['_family']
            assert current['name'][0]['family'] in ('RestRace','FhirRace')
            same, _ = call(fhir+key,200,'PUT',current,**{'If-Match':'W/"2"'})
            assert same['meta']['versionId']=='3'
            dto, _ = call(rest+key,200)
            identical, _ = call(rest+key,200,'PUT',dto,**{'If-Match':'W/"3"'})
            assert identical['version']==4
            assert call(fhir+key,200)[0]['name']==current['name']
            call(rest+key,409,'PUT',{'names':[{'family':'Stale'}]},**headers)
            call(fhir+key,412,'PUT',initial,**headers)
        events, _ = call(rest+key+'/audit',200,token='alpha-auditor')
        assert sum(e['action']==('delete' if deleting else 'update') for e in events)==(1 if deleting else 3)
    print('Verified two-tenant allocation, update/delete races and identical PUT')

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
    capability()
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
    contract()
    validation_and_duplicates()
    negative_routes()
    concurrent_writes()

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
