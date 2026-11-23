#!/usr/bin/env python3
"""SEC-A01-01: executable operation x actor matrix on an isolated HTTP fixture."""
import argparse
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
from datetime import datetime, timedelta, timezone

from journeys import Journeys, FixtureError, fields, contains, page_contains
from traffic import exchange, operations
from run import Fixture, IMAGES, ROOT, OPENAPI, java_environment

ACTORS = ('public', 'owner', 'admin', 'root')
TABLES = ('users', 'bookings', 'trips', 'routes', 'vehicles', 'locations', 'bus_operators')

class Matrix:
    def __init__(self, journey):
        self.j = journey
        self.results = []
        self.counter = 0
        self.declared = {op for op in operations(json.loads(OPENAPI.read_text())) if op.split(' ', 1)[1].startswith('/api/')}

    def setup_call(self, method, path, body=None, actor='admin', status=201):
        response, _ = exchange(self.j.port, method, path, body, self.j.tokens.get(actor))
        if response.status != status:
            raise FixtureError(f'fixture {method} {path} returned {response.status}, expected {status}')
        return response.data()

    def snapshot(self):
        # Stable hash of complete application rows; no secrets are emitted to the report.
        return self.j.sql("SELECT md5(concat_ws('|', " + ','.join(
            "(SELECT coalesce(string_agg(row_to_json(t)::text, '' ORDER BY t.id), '') FROM " + name + ' t)' for name in TABLES) + '))')

    def case(self, method, path, template, group, actor, success, body=None, verify=None):
        expected = success if group == 'P' or (group == 'I' and actor != 'public') or (group == 'U' and actor == 'owner') or (group == 'B' and actor != 'public') or (group == 'A' and actor in ('admin', 'root')) or (group == 'R' and actor == 'root') else (401 if actor == 'public' else 403)
        before = self.snapshot() if expected in (401, 403) and method != 'GET' else None
        response, _ = exchange(self.j.port, method, path, body, self.j.tokens.get(actor))
        data = response.data()
        safe_error = (expected not in (401, 403) or (isinstance(data, dict) and data.get('status') == expected and data.get('path') == path.split('?')[0] and data.get('error') == ('UNAUTHORIZED' if expected == 401 else 'FORBIDDEN')))
        invariant = before is None or before == self.snapshot()
        content = expected in (401, 403) or (verify is not None and bool(verify(data, response)))
        passed = response.status == expected and safe_error and invariant and content
        self.results.append({'id': f'SEC-A01-01::{method} {template}::{actor}', 'operation': f'{method} {template}', 'actor': actor, 'expected': expected, 'actual': response.status, 'error_contract': safe_error, 'state_unchanged': invariant if before is not None else None, 'content_assertion': content, 'status': 'PASS' if passed else 'FAIL'})
        print(self.results[-1]['id'], self.results[-1]['status'], flush=True)
        return data

    def run(self):
        j = self.j
        # Existing journey establishes four verified identities and the catalog.
        j.auth(False)
        if any(r['status'] != 'PASS' for r in j.results): raise FixtureError('identity control failed')
        j.catalog()
        if any(r['status'] != 'PASS' for r in j.results): raise FixtureError('catalog control failed')
        trip = j.trip_id
        owner_id = j.owner[1]
        booking_body = {'tripId': trip, 'passengerName': 'Matrix Passenger', 'passengerPhone': '0901234567', 'quantity': 1}
        booked = self.setup_call('POST', '/api/bookings', booking_body, 'owner')
        booking = booked['id']
        ids = {name: int(j.sql('SELECT id FROM ' + table + ' ORDER BY id DESC LIMIT 1')) for name, table in [('location','locations'),('operator','bus_operators'),('vehicle','vehicles'),('route','routes')]}
        route_origin, route_dest = map(int, j.sql(f'SELECT origin_id, destination_id FROM routes WHERE id={ids["route"]}').split('|'))
        base_loc = {'name':'Matrix Updated','province':'Fixture Province','address':'Fixture Street'}
        op = {'name':'Security Bus','address':'Matrix Depot','email':'operator@security.example.com','phone':'0901234567','status':'ACTIVE'}
        vehicle = {'operatorId':ids['operator'],'licensePlate':'29B12345','vehicleType':'Coach','seatCapacity':3,'status':'ACTIVE'}
        route = {'originId':route_origin,'destinationId':route_dest,'estimatedDurationMinutes':100,'status':'ACTIVE'}
        for actor in ACTORS:
            # Catalog reads are deliberately asserted against fixture identities.
            read_specs = [('/api/admin/bookings', 'A', booking),('/api/admin/locations','A',ids['location']),('/api/admin/operators','A',ids['operator']),('/api/admin/routes','A',ids['route']),('/api/admin/trips','A',trip),('/api/admin/vehicles','A',ids['vehicle']),('/api/locations','P',ids['location']),('/api/trips','P',trip),('/api/users/me/bookings','U',booking)]
            paginated_paths = {'/api/admin/bookings', '/api/admin/trips', '/api/trips', '/api/users/me/bookings'}
            for path, group, identifier in read_specs:
                verify_contains = page_contains if path in paginated_paths else contains
                self.case('GET', path, path, group, actor, 200,
                          verify=lambda data, _, identifier=identifier, check=verify_contains: check(data, identifier))
            self.case('GET',f'/api/trips/{trip}','/api/trips/{tripId}','P',actor,200,verify=lambda d,r: fields(d,id=trip))
            for path in ('/api/auth/me','/api/users/me'):
                actor_id = {'owner':owner_id,'admin':j.admin_id,'root':int(j.sql("SELECT id FROM users WHERE email='root@security.example.com'"))}.get(actor)
                self.case('GET',path,path,'I',actor,200,verify=lambda d,r,actor_id=actor_id: fields(d,id=actor_id))
            self.case('PUT','/api/users/me','/api/users/me','I',actor,200,{'fullName':'Matrix Profile','phone':'0912345678'},verify=lambda d,r: fields(d,fullName='Matrix Profile',phone='0912345678'))
            self.case('GET',f'/api/bookings/{booking}','/api/bookings/{bookingId}','B',actor,200,verify=lambda d,r: fields(d,id=booking,status='CONFIRMED'))
            # Cancel needs its own booking, including for denied actors.
            b = self.setup_call('POST','/api/bookings',booking_body,'owner')['id']
            self.case('DELETE',f'/api/bookings/{b}','/api/bookings/{bookingId}','B',actor,200,verify=lambda d,r,b=b: fields(d,id=b,status='CANCELLED'))
            # Restore a seat when an expected denial leaves the fixture booking intact.
            if actor == 'public': self.setup_call('DELETE',f'/api/bookings/{b}',actor='owner',status=200)
            bdata = self.case('POST','/api/bookings','/api/bookings','U',actor,201,booking_body,verify=lambda d,r: fields(d,tripId=trip,status='CONFIRMED',quantity=1))
            if actor == 'owner': self.setup_call('DELETE',f'/api/bookings/{bdata["id"]}',actor='owner',status=200)
            self.case('PUT',f'/api/admin/users/{j.other_id}/role','/api/admin/users/{userId}/role','R',actor,200,{'role':'ADMIN'},verify=lambda d,r: fields(d,id=j.other_id,role='ADMIN') and j.sql(f"SELECT r.name FROM users u JOIN roles r ON r.id=u.role_id WHERE u.id={j.other_id}") == 'ADMIN')
            if actor == 'root': self.setup_call('PUT', f'/api/admin/users/{j.other_id}/role', {'role':'USER'}, 'root', 200)
            for name, body in [('locations',base_loc),('operators',op),('vehicles',vehicle),('routes',route)]:
                ident=ids[name[:-1]]
                self.case('PUT',f'/api/admin/{name}/{ident}',f'/api/admin/{name}/{{{name[:-1]}Id}}','A',actor,200,body,verify=lambda d,r,ident=ident: fields(d,id=ident))
            self.case('PUT',f'/api/admin/trips/{trip}','/api/admin/trips/{tripId}','A',actor,200,j.trip_body,verify=lambda d,r: fields(d,id=trip))
            # Create dedicated trip for each delete; never modify the shared booking trip.
            new_trip = self.setup_call('POST','/api/admin/trips',{**j.trip_body,'vehicleId':ids['vehicle'], 'departureTime':(datetime.now(timezone.utc)+timedelta(days=10+ACTORS.index(actor)*2)).replace(tzinfo=None,microsecond=0).isoformat(),'arrivalTime':(datetime.now(timezone.utc)+timedelta(days=10+ACTORS.index(actor)*2,hours=2)).replace(tzinfo=None,microsecond=0).isoformat()})['id']
            self.case('DELETE',f'/api/admin/trips/{new_trip}','/api/admin/trips/{tripId}','A',actor,200,verify=lambda d,r,new_trip=new_trip: fields(d,id=new_trip,status='CANCELLED'))
            n=ACTORS.index(actor)
            create = [('locations',{'name':f'Matrix Location {n}','province':'Fixture Province','address':f'Street {n}'}),('operators',{'name':f'Matrix Operator {n}','address':'Depot','phone':'0901234567','email':f'matrix-op-{n}@security.example.com'}),('vehicles',{'operatorId':ids['operator'],'licensePlate':f'30A1000{n}','vehicleType':'Coach','seatCapacity':4})]
            for name,body in create:
                self.case('POST',f'/api/admin/{name}',f'/api/admin/{name}','A',actor,201,body,verify=lambda d,r: isinstance(d,dict) and isinstance(d.get('id'),int))
            # Distinct route endpoints avoid duplicate routes.
            a=self.setup_call('POST','/api/admin/locations',{'name':f'Route Origin {n}','province':'Fixture','address':'Street'})['id']
            z=self.setup_call('POST','/api/admin/locations',{'name':f'Route Destination {n}','province':'Fixture','address':'Street'})['id']
            self.case('POST','/api/admin/routes','/api/admin/routes','A',actor,201,{'originId':a,'destinationId':z,'estimatedDurationMinutes':90},verify=lambda d,r: isinstance(d,dict) and isinstance(d.get('id'),int))
            depart=(datetime.now(timezone.utc)+timedelta(days=30+n*2)).replace(tzinfo=None,microsecond=0)
            tb={**j.trip_body,'departureTime':depart.isoformat(),'arrivalTime':(depart+timedelta(hours=2)).isoformat()}
            self.case('POST','/api/admin/trips','/api/admin/trips','A',actor,201,tb,verify=lambda d,r: isinstance(d,dict) and isinstance(d.get('id'),int) and d.get('status')=='SCHEDULED')
            email=f'matrix-{n}@security.example.com'
            registration={'fullName':'Matrix Test','email':email,'password':j.passwords['user'],'phone':'0901234567'}
            self.case('POST','/api/auth/register','/api/auth/register','P',actor,201,registration,verify=lambda d,r: fields(d,email=email,role='USER',emailVerified=False))
            code,_=j.otp(email)
            self.case('POST','/api/auth/verify-email','/api/auth/verify-email','P',actor,204,{'email':email,'code':code},verify=lambda d,r: r.body=='')
            self.case('POST','/api/auth/login','/api/auth/login','P',actor,200,{'email':email,'password':j.passwords['user']},verify=lambda d,r: isinstance(d,dict) and isinstance(d.get('token'),str) and fields(d.get('user'),email=email,role='USER'))
            self.case('POST','/api/auth/resend-verification','/api/auth/resend-verification','P',actor,202,{'email':f'absent-{n}@security.example.com'},verify=lambda d,r: isinstance(d,dict) and set(d)=={'message'})
        actual={(r['operation'],r['actor']) for r in self.results}
        required={(op,actor) for op in self.declared for actor in ACTORS}
        if actual != required or len(self.results)!=len(required):
            raise FixtureError(f'matrix inventory mismatch: missing={sorted(required-actual)}, extra={sorted(actual-required)}')
        # A second USER is an explicit ownership boundary, in addition to the four-role matrix.
        self.case('GET', f'/api/bookings/{booking}', '/api/bookings/{bookingId}', 'X', 'other', 200)
        self.case('DELETE', f'/api/bookings/{booking}', '/api/bookings/{bookingId}', 'X', 'other', 200)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=ROOT/'target/security/authorization-matrix.json')
    args=parser.parse_args()
    if args.output.exists(): parser.error('output already exists; choose a new path')
    temp=tempfile.TemporaryDirectory(prefix='bus-authorization-matrix-')
    fixture=Fixture(Path(temp.name)); results=[]; error=None; cleanup={}
    try:
        env, version=java_environment()
        env.update({'AUTH_RATE_REGISTER_LIMIT':'100','AUTH_RATE_LOGIN_LIMIT':'100','AUTH_RATE_VERIFY_LIMIT':'100','AUTH_RATE_RESEND_LIMIT':'100'})
        build=fixture.start(['sh','./mvnw','-B','-DskipTests','package'],'build.log',cwd=ROOT,env=env)
        if build.wait(timeout=600): raise FixtureError('Maven package failed; see build log in temporary fixture')
        jar=next((ROOT/'target').glob('busbooking-*.jar'))
        db=fixture.postgres(fixture.ensure_image(IMAGES['postgres']))
        smtp,mail=fixture.mailpit(fixture.ensure_image(IMAGES['mailpit']))
        port=fixture.backend(jar,env,db,smtp)
        j=Journeys(port,mail,{op for op in operations(json.loads(OPENAPI.read_text())) if op.split(' ',1)[1].startswith('/api/')},fixture.passwords,fixture.sql)
        matrix=Matrix(j); results=matrix.results; matrix.run()
    except Exception as exc:
        error=f'{type(exc).__name__}: {exc}'
        print(error,file=sys.stderr)
    finally:
        cleanup_errors=fixture.cleanup(cleanup)
        temp.cleanup()
    passed=not error and not cleanup_errors and len(results)==130 and all(x['status']=='PASS' for x in results)
    args.output.parent.mkdir(parents=True,exist_ok=True)
    args.output.write_text(json.dumps({'status':'PASS' if passed else 'FAIL','expected_cases':130,'completed_cases':len(results),'results':results,'error':error,'cleanup_errors':cleanup_errors,'cleanup':cleanup},indent=2)+'\n')
    print(f"{'PASS' if passed else 'FAIL'}: {len(results)}/130; {args.output}")
    return 0 if passed else 1

if __name__=='__main__': sys.exit(main())
