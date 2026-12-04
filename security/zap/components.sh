#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."

output=${1:?Set an evidence directory}
module=${2:-backend}
mkdir -p "$output"
case "$module" in
    backend)
        module_dir=.
        tests=(BookingServiceTest BookingWindowTest RoleManagementServiceTest AuthRequestRateLimiterTest PagingTest
            SmtpEmailVerificationSenderTest OpenApiContractIntegrationTest
            'JwtServiceTest#issuedTokenUsesRs256+rejectsExpiredTokensAtTheExactBoundaryWithoutSleep+rejectsDifferentKeysAndIssuer'
            'JwtAuthIntegrationTest#productionWiringIssuesRealJwtOnlyAfterEmailVerification+validTokenCannotAuthenticateAfterAccountIsDisabled+validTokenCannotAuthenticateAfterAccountDeletion+validTokenCannotAuthenticateAfterEmailVerificationIsRevoked'
            'AuthHttpIntegrationTest#rejectsInvalidFieldsUnicodeByteOverflowAndUnsupportedPrivilegeFields+expiredOtpIsRejectedAndSmtpFailureLeavesARecoverableAccount+duplicateRegistrationReturns409+resendAcknowledgementDoesNotDistinguishVerifiedAndUnknownAccounts+infrastructureFailuresInFilterAndMvcAre500WithoutLeakingDetails'
            'AuthServiceIntegrationTest#registrationSendsOtpAndLoginSucceedsOnlyAfterOneTimeVerification+wrongAttemptsPersistAndFiveFailuresBlockEvenCorrectCode+expiresExactlyAtTenMinutesWithoutSleeping+resendingHasCooldownAndInvalidatesPreviousChallenge+inactivePendingUserCannotVerifyOrReceiveResend+persistedChallengesStayBoundToTheirOwnAccount+smtpFailureKeepsRecoverablePendingAccountAndResendWorks+mailTransportHasFiniteConnectReadAndWriteTimeouts'
            'TripBookingIntegrationTest#bookingLifecyclePersistsValuesProtectsOwnershipAndRestoresSeats+departedTripStaysReadableButCannotBeBooked'
            'PaginationIntegrationTest#bookingHistoryIsPagedNewestFirstAndOnlyContainsOwnBookings+adminBookingListCountsOnlyFilteredRows+adminTripListPagesTripsInEveryState'
            'BookingIdempotencyIntegrationTest#concurrentSameKeyCreatesExactlyOneBooking+replayAfterCancelReturnsCancelledBookingWithoutRebooking+sameKeyFromTwoUsersCreatesTwoBookings+sameKeyDifferentPayloadIs422'
            'AdminManagementIntegrationTest#twoDifferentUsersCannotBookTheFinalSeat+confirmedBookingPreventsCancellationWithoutChangingAnything+adminBookingListIncludesMultipleUsersAndCombinesFiltersWithoutSecrets+readAndCreateRequireAdminRoleAndValidJwt+passengerBookingFunctionsKeepTheirUserOnlyRole+inventoryUsesTripCapacityAcrossTwoOrdinaryGroupReservations+bookingWaitsForCancellationAndCannotBookCancelledTrip+bothAdminRolesUseExistingBookingDetailAndCancellationWhileUserOwnershipRemainsEnforced'
            'DatabaseTimeoutIntegrationTest#connectionsCarryConfiguredTimeouts'
            'ForwardedClientIpIntegrationTest$TrustedPeer#rateLimitIsKeyedByForwardedClient'
            'ForwardedClientIpIntegrationTest$UntrustedPeer#forwardedHeaderFromUntrustedPeerIsIgnored'
            'ProfileAndRolesIntegrationTest#readsAndUpdatesOwnProfileWithExistingJwtAndMatchingAuthMe+onlyDocumentedProfileAndBookingPropertiesAreWritable+rejectsInvalidEditableFieldsWithoutChangingProfile+dedicatedProfileUpdateDoesNotOverwriteConcurrentRoleOrReviveAnIneligibleUser+onlySuperAdminCanPromoteAndDemoteAndOldJwtSeesTheNewRole+cannotCreateAnotherSuperAdminOrChangeTheSuperAdminsRole+promotionRequiresVerifiedActiveTargetButDemotionCanRevokeAnInactiveAdminsRole+dataLayerRechecksActorAndTargetBeforeUpdatingRoles+bootstrapSmtpFailureLeavesPendingRootRecoverableByResend')
        ;;
    gateway)
        module_dir=gateway
        tests=(EdgeRateLimitGatewayFilterFactoryTest
            'GatewayEdgeIntegrationTest#responseCarriesRequestIdAndSingleSecurityHeaders+gatewayGeneratedErrorsAlsoCarryRequestIdAndSecurityHeaders+keepAliveClientSendingACompleteOverLimitBodyReads413AndKeepsItsConnection+bodyExactlyAtLimitPasses+adminBodyLimitIs16KB+forwardsOnePeerAddressAndOneTransportScheme'
            'GatewayRoutingIntegrationTest#gatewayInventoryMatchesApiOperationsAndJwtPolicy+edgePortDoesNotServeActuatorButManagementPortDoes'
            'EdgeJwtVerifierTest#validTokenReturnsItsSubject+validOneSecondBeforeExpiry+invalidExactlyAtExpiry+wrongIssuerIsRejected+tokenFromAnotherRsaKeyIsRejected'
            'GatewayUpstreamFailureIntegrationTest#slowBackendIs504WithinRouteTimeout+timeoutsAndPoolLimitsAreBound+gatewayErrorBodiesNeverLeakInternals'
            'EdgeCorsIntegrationTest#actualRequestFromAllowedOriginHasExactlyOneAllowOriginHeader+actualRequestFromUnknownOriginIs403JsonAndNotForwarded+requestsWithoutOriginAreUntouched')
        ;;
    *) echo 'Usage: bash security/zap/components.sh OUTPUT_DIR [backend|gateway]' >&2; exit 2 ;;
esac
selectors=$(IFS=,; printf '%s' "${tests[*]}")

{
    printf 'Module: %s\nSubmission: %s\nGitHub Actions run: %s attempt %s\n' \
        "$module" "$(git rev-parse HEAD)" "${GITHUB_RUN_ID:-local}" "${GITHUB_RUN_ATTEMPT:-local}"
    ./mvnw -version
} > "$output/runtime.txt"

status=0
./mvnw -B -ntp -f "$module_dir/pom.xml" "-Dtest=$selectors" clean test || status=$?
python3 - "$output" "$module" "$module_dir" "$status" "${tests[@]}" <<'PY'
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

output, module, module_dir, status, *selectors = sys.argv[1:]
expected = {suite: methods.split('+') if methods else []
            for suite, _, methods in map(lambda spec: spec.partition('#'), selectors)}
suites = {}
signals = {}
duplicates = []
signal_fields = {
    ('AdminManagementIntegrationTest', 'readAndCreateRequireAdminRoleAndValidJwt'):
        ('admin_write', ('denied_status', 'rows_after_denial', 'rows_after_allowed')),
    ('AdminManagementIntegrationTest', 'inventoryUsesTripCapacityAcrossTwoOrdinaryGroupReservations'):
        ('allocation', ('trip_capacity', 'confirmed_account_seats')),
    ('AdminManagementIntegrationTest', 'bookingWaitsForCancellationAndCannotBookCancelledTrip'):
        ('cancelled_trip', ('reservation_denied', 'cancelled', 'remaining_seats', 'booking_rows')),
    ('AdminManagementIntegrationTest', 'bothAdminRolesUseExistingBookingDetailAndCancellationWhileUserOwnershipRemainsEnforced'):
        ('privileged_cancellation', tuple(f'{role}_{field}' for role in ('admin', 'super_admin') for field in (
            'cancel_status', 'booking_cancelled', 'seats_before', 'seats_after', 'repeat_status', 'seats_after_repeat'))),
    ('AuthServiceIntegrationTest', 'persistedChallengesStayBoundToTheirOwnAccount'):
        ('challenge_binding', ('mismatched_accepted', 'other_attempts')),
    ('AuthServiceIntegrationTest', 'smtpFailureKeepsRecoverablePendingAccountAndResendWorks'):
        ('mail_recovery', ('pending_challenges', 'resumed_verified')),
    ('BookingIdempotencyIntegrationTest', 'sameKeyDifferentPayloadIs422'):
        ('replay_conflict', ('seats_after_conflict', 'bookings_after_conflict')),
    ('DatabaseTimeoutIntegrationTest', 'connectionsCarryConfiguredTimeouts'):
        ('database_budget', ('lock_is_two_seconds', 'statement_is_three_seconds')),
    ('TripBookingIntegrationTest', 'bookingLifecyclePersistsValuesProtectsOwnershipAndRestoresSeats'):
        ('cancellation', ('is_cancelled', 'seats_after_repeat', 'denial_status',
                          'booking_status_unchanged', 'seats_before_denial', 'seats_after_denial')),
    ('TripBookingIntegrationTest', 'departedTripStaysReadableButCannotBeBooked'):
        ('departure_cutoff', ('before_status', 'before_seats', 'before_bookings',
                              'at_status', 'at_seats', 'at_bookings',
                              'after_status', 'after_seats', 'after_bookings')),
    ('EdgeRateLimitGatewayFilterFactoryTest', 'unexpectedRedisReplyUsesDegradedDecisionWithoutLeakingDetails'):
        ('redis_reply', ('degraded_forwarded', 'unknown_decision_status')),
    ('GatewayEdgeIntegrationTest', 'forwardsOnePeerAddressAndOneTransportScheme'):
        ('forwarding', ('peer_values', 'scheme_values', 'peer_verified')),
}
for path in sorted((Path(module_dir) / 'target/surefire-reports').glob('TEST-*.xml')):
    root = ET.parse(path).getroot()
    for case in root.findall('testcase'):
        name = case.get('classname', '').rsplit('.', 1)[-1]
        if name not in expected:
            continue
        states = ('failure', 'error', 'skipped')
        display = case.get('name')
        method = display.partition('(')[0]
        suites.setdefault(name, {})[display] = next((s for s in states if case.find(s) is not None), 'pass')
        if (name, method) not in signal_fields:
            continue
        signal_id, fields = signal_fields[name, method]
        pattern = 'CLASSROOM_EVIDENCE ' + signal_id + ''.join(
            ' ' + field + r'=(true|false|[0-9]{1,6})' for field in fields)
        matches = [match.groups() for line in case.findtext('system-out', '').splitlines()
                   if (match := re.fullmatch(pattern, line))]
        if len(matches) == 1 and signal_id not in signals:
            signals[signal_id] = {field: json.loads(value) for field, value in zip(fields, matches[0])}
        elif matches:
            duplicates.append(signal_id)
suites = {name: dict(sorted(cases.items())) for name, cases in sorted(suites.items())}
methods_found = {suite: {display.partition('(')[0]: result for display, result in cases.items()}
                 for suite, cases in suites.items()}
missing = [name for name in expected if not suites.get(name)]
missing_tests = [f'{suite}#{method}' for suite, methods in expected.items() for method in methods
                 if method not in methods_found.get(suite, {})]
invalid_tests = [f'{suite}#{method}' for suite, cases in suites.items() for method, result in cases.items()
                 if result in ('skipped', 'error')]
failed_tests = [f'{suite}#{method}' for suite, cases in suites.items() for method, result in cases.items()
                if result == 'failure']
missing_signals = [signal_id for (suite, method), (signal_id, _) in signal_fields.items()
                   if methods_found.get(suite, {}).get(method) == 'pass' and signal_id not in signals]
if missing or missing_tests or invalid_tests or missing_signals or duplicates or (int(status) != 0 and not failed_tests):
    verdict, code = 'invalid', 2
elif failed_tests:
    verdict, code = 'check failed', 1
else:
    verdict, code = 'pass', 0
data = {'module': module, 'maven_exit': int(status), 'verdict': verdict,
        'suites': suites, 'missing_suites': missing, 'missing_tests': missing_tests,
        'invalid_tests': invalid_tests, 'failed_tests': failed_tests, 'observations': signals,
        'missing_observations': missing_signals, 'duplicate_observations': duplicates}
(Path(output) / 'component-results.json').write_text(json.dumps(data, indent=2) + '\n')
raise SystemExit(code)
PY
