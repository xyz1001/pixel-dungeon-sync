"""Fixed registration deadlines, selected by the durable operation marker."""
from datetime import datetime, timedelta, timezone


TRIAL_DURATION_MS = 72 * 60 * 60 * 1000
GRACE_REGISTRATION_PREFIX = 'registration_grace_'
_EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)
_MAX_INTEGER = 2**63 - 1


def registration_expiry_ms(created_ms, operation_id):
    if type(created_ms) is not int or created_ms < 0 or not isinstance(operation_id, str):
        raise ValueError('invalid registration expiry input')
    deadline = created_ms + TRIAL_DURATION_MS
    return account_expiry_ms(deadline, operation_id)


def account_expiry_ms(trial_deadline_ms, operation_id):
    if (type(trial_deadline_ms) is not int or not 0 <= trial_deadline_ms <= _MAX_INTEGER
            or not isinstance(operation_id, str)):
        raise ValueError('registration expiry out of range')
    if not operation_id.startswith(GRACE_REGISTRATION_PREFIX):
        return trial_deadline_ms
    try:
        instant = _EPOCH + timedelta(milliseconds=trial_deadline_ms)
        try:
            anniversary = instant.replace(year=instant.year + 1)
        except ValueError:
            if instant.month != 2 or instant.day != 29:
                raise
            # The client's minus-one-year rule cannot produce February 29
            # from a non-leap year. Use the earliest deadline that does not
            # shorten the trial.
            anniversary = datetime(instant.year + 1, 3, 1, tzinfo=timezone.utc)
        delta = anniversary - _EPOCH
        result = (delta.days * 86400 + delta.seconds) * 1000 + delta.microseconds // 1000
        if result > _MAX_INTEGER:
            raise ValueError('registration expiry out of range')
        return result
    except (OverflowError, ValueError):
        raise ValueError('registration expiry out of range') from None
