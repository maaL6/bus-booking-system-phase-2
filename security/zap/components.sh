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
            'AuthHttpIntegrationTest#expiredOtpIsRejectedAndSmtpFailureLeavesARecoverableAccount+duplicateRegistrationReturns409'
            'AuthServiceIntegrationTest#registrationSendsOtpAndLoginSucceedsOnlyAfterOneTimeVerification+wrongAttemptsPersistAndFiveFailuresBlockEvenCorrectCode+expiresExactlyAtTenMinutesWithoutSleeping+resendingHasCooldownAndInvalidatesPreviousChallenge+verifiedUnknownAndInactiveAccountsDoNotReceiveResendMail+smtpFailureKeepsRecoverablePendingAccountAndResendWorks'
            'TripBookingIntegrationTest#bookingLifecyclePersistsValuesProtectsOwnershipAndRestoresSeats'
            'PaginationIntegrationTest#bookingHistoryIsPagedNewestFirstAndOnlyContainsOwnBookings+adminBookingListCountsOnlyFilteredRows+adminTripListPagesTripsInEveryState'
            'BookingIdempotencyIntegrationTest#concurrentSameKeyCreatesExactlyOneBooking+replayAfterCancelReturnsCancelledBookingWithoutRebooking+sameKeyFromTwoUsersCreatesTwoBookings'
            'AdminManagementIntegrationTest#twoDifferentUsersCannotBookTheFinalSeat+confirmedBookingPreventsCancellationWithoutChangingAnything+adminBookingListIncludesMultipleUsersAndCombinesFiltersWithoutSecrets+readAndCreateRequireAdminRoleAndValidJwt'
            'ProfileAndRolesIntegrationTest#readsAndUpdatesOwnProfileWithExistingJwtAndMatchingAuthMe+onlyDocumentedProfileAndBookingPropertiesAreWritable+rejectsInvalidEditableFieldsWithoutChangingProfile+dedicatedProfileUpdateDoesNotOverwriteConcurrentRoleOrReviveAnIneligibleUser+onlySuperAdminCanPromoteAndDemoteAndOldJwtSeesTheNewRole+cannotCreateAnotherSuperAdminOrChangeTheSuperAdminsRole+promotionRequiresVerifiedActiveTargetButDemotionCanRevokeAnInactiveAdminsRole+dataLayerRechecksActorAndTargetBeforeUpdatingRoles+bootstrapSmtpFailureLeavesPendingRootRecoverableByResend')
        ;;
    gateway)
        module_dir=gateway
        tests=(EdgeRateLimitGatewayFilterFactoryTest
            'GatewayEdgeIntegrationTest#responseCarriesRequestIdAndSingleSecurityHeaders+gatewayGeneratedErrorsAlsoCarryRequestIdAndSecurityHeaders+keepAliveClientSendingACompleteOverLimitBodyReads413AndKeepsItsConnection+bodyExactlyAtLimitPasses+adminBodyLimitIs16KB'
            'GatewayRoutingIntegrationTest#gatewayInventoryMatchesApiOperationsAndJwtPolicy+edgePortDoesNotServeActuatorButManagementPortDoes'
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
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

output, module, module_dir, status, *selectors = sys.argv[1:]
expected = {suite: methods.split('+') if methods else []
            for suite, _, methods in map(lambda spec: spec.partition('#'), selectors)}
suites = {}
for path in sorted((Path(module_dir) / 'target/surefire-reports').glob('TEST-*.xml')):
    root = ET.parse(path).getroot()
    name = root.get('name', '').rsplit('.', 1)[-1]
    if name in expected:
        cases = {}
        for case in root.findall('testcase'):
            states = ('failure', 'error', 'skipped')
            cases[case.get('name')] = next((s for s in states if case.find(s) is not None), 'pass')
        suites[name] = dict(sorted(cases.items()))
missing = [name for name in expected if not suites.get(name)]
missing_tests = [f'{suite}#{method}' for suite, methods in expected.items() for method in methods
                 if method not in suites.get(suite, {})]
invalid_tests = [f'{suite}#{method}' for suite, cases in suites.items() for method, result in cases.items()
                 if result in ('skipped', 'error')]
failed_tests = [f'{suite}#{method}' for suite, cases in suites.items() for method, result in cases.items()
                if result == 'failure']
if missing or missing_tests or invalid_tests or (int(status) != 0 and not failed_tests):
    verdict, code = 'invalid', 2
elif failed_tests:
    verdict, code = 'check failed', 1
else:
    verdict, code = 'pass', 0
data = {'module': module, 'maven_exit': int(status), 'verdict': verdict,
        'suites': suites, 'missing_suites': missing, 'missing_tests': missing_tests,
        'invalid_tests': invalid_tests, 'failed_tests': failed_tests}
(Path(output) / 'component-results.json').write_text(json.dumps(data, indent=2) + '\n')
raise SystemExit(code)
PY
