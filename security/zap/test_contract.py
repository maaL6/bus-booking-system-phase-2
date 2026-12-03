"""Offline regressions for the response assertions used by the passive suite."""

import unittest

from suite import matches_error


class BookingDenialContractTest(unittest.TestCase):
    path = "/api/bookings/17"
    message = "You do not have permission to perform this operation"

    def envelope(self):
        return {"timestamp": "2026-12-03T04:05:06.789Z", "status": 403, "error": "FORBIDDEN",
                "message": self.message, "path": self.path}

    def check(self, envelope):
        return matches_error(envelope, 403, "FORBIDDEN", self.message, self.path)

    def test_standard_denial_is_accepted(self):
        self.assertTrue(self.check(self.envelope()))

    def test_nested_private_marker_is_rejected(self):
        envelope = self.envelope()
        envelope["details"] = {"fixture": [{"passengerName": "Synthetic Passenger"}]}
        self.assertFalse(self.check(envelope))

    def test_known_fields_cannot_carry_arbitrary_values(self):
        for field in ("message", "path", "timestamp"):
            with self.subTest(field=field):
                envelope = self.envelope()
                envelope[field] = "Synthetic Passenger"
                self.assertFalse(self.check(envelope))
