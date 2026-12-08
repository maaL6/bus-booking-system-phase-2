// Differences between the two code bases that the load scripts must hide.
//   init             GET /api/trips returns a bare JSON array with every match.
//   current(-*)      GET /api/trips returns a page object {content, page, size, ...}, at most 20 per page.
import http from 'k6/http';

export const TARGET = __ENV.TARGET;
export const BASE_URL = __ENV.BASE_URL;
export const REQUEST_TIMEOUT = __ENV.REQUEST_TIMEOUT || '10s';

if (!BASE_URL || !['init', 'current', 'current-nocache', 'current-pooled'].includes(TARGET)) {
    throw new Error('BASE_URL and TARGET (init | current | current-nocache | current-pooled) are required');
}

export function tripsOf(response) {
    const body = response.json();
    return Array.isArray(body) ? body : body.content;
}

export function searchUrl({ originId, destinationId, departureDate }) {
    let url = `${BASE_URL}/api/trips?originId=${originId}&destinationId=${destinationId}`;
    if (departureDate) {
        url += `&departureDate=${departureDate}`;
    }
    return url;
}

export function tripUrl(tripId) {
    return `${BASE_URL}/api/trips/${tripId}`;
}

// Returns the access token, or null when the login was refused.
export function login(email, password) {
    const response = http.post(`${BASE_URL}/api/auth/login`, JSON.stringify({ email, password }), {
        headers: { 'Content-Type': 'application/json' },
        timeout: '30s',
        tags: { kind: 'login', name: 'login' },
    });
    return response.status === 200 ? response.json('token') : null;
}

export function bookingRequest(token, tripId, quantity) {
    return {
        url: `${BASE_URL}/api/bookings`,
        body: JSON.stringify({
            tripId,
            passengerName: 'Load Test',
            passengerPhone: '0900000000',
            quantity,
        }),
        params: {
            headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
            timeout: REQUEST_TIMEOUT,
        },
    };
}
