from datetime import datetime
import unittest

from registration_expiry import GRACE_REGISTRATION_PREFIX, registration_expiry_ms


class RegistrationExpiryTests(unittest.TestCase):
    def test_leap_day_deadline_rounds_forward_without_shortening_trial(self):
        def ms(instant):
            return int(datetime.fromisoformat(instant).timestamp() * 1000)

        operation = GRACE_REGISTRATION_PREFIX + '0' * 32
        created = ms('2028-02-26T12:34:56.789+00:00')
        self.assertEqual(ms('2029-03-01T00:00:00+00:00'), registration_expiry_ms(created, operation))
