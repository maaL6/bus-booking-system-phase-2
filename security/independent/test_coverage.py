import unittest
from coverage import compile_paths, observe

class CoverageTest(unittest.TestCase):
    def test_tracks_actual_actor_status_and_parameterized_path(self):
        operations = compile_paths({'paths': {'/api/bookings/{id}': {'get': {}}}})
        tokens = {'user': 'user-token', 'admin': 'admin-token'}
        observe(operations, {'requestHeader': 'GET http://localhost:8086/api/bookings/12?q=1 HTTP/1.1\r\nAuthorization: Bearer admin-token\r\n', 'responseHeader': 'HTTP/1.1 403 Forbidden\r\n'}, tokens)
        self.assertEqual(dict(operations[('GET', '/api/bookings/{id}')][1]), {'admin:403': 1})

if __name__ == '__main__':
    unittest.main()
