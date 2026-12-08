// Fixture lists exported by dataset/build_snapshot.sh, shared by all VUs.
import { SharedArray } from 'k6/data';
import { login } from './target.js';

const DIR = __ENV.FIXTURES_DIR;
if (!DIR) {
    throw new Error('FIXTURES_DIR is required');
}

const routes = new SharedArray('routes', () => JSON.parse(open(`${DIR}/routes.json`)));
const users = new SharedArray('users', () => JSON.parse(open(`${DIR}/users.json`)));
const bookable = new SharedArray('bookable', () => JSON.parse(open(`${DIR}/meta.json`)).bookableTripIds);
export const meta = (() => {
    const all = JSON.parse(open(`${DIR}/meta.json`));
    return {
        today: all.today,
        searchDates: all.searchDates,
        contentionTripIds: all.contentionTripIds,
        contentionSeats: all.contentionSeats,
    };
})();

export const SEED_PASSWORD = 'Seed@12345';

function randomInt(n) {
    return Math.floor(Math.random() * n);
}

// Skewed popularity: cubing a uniform draw sends about 58 % of the picks to the first 20 % of routes.
export function pickRoute() {
    return routes[Math.floor(routes.length * Math.pow(Math.random(), 3))];
}

export function pickDate() {
    return meta.searchDates[randomInt(meta.searchDates.length)];
}

export function pickBookableTrip() {
    return bookable[randomInt(bookable.length)];
}

export function pick(list) {
    return list[randomInt(list.length)];
}

// Logs in `count` seed users one after another (the current code limits concurrent BCrypt work) and
// returns their tokens. Fails the run if fewer than 90 % of the logins succeed.
export function loginUsers(count) {
    const tokens = [];
    for (let i = 0; i < count && i < users.length; i++) {
        let token = null;
        for (let attempt = 0; attempt < 3 && !token; attempt++) {
            token = login(users[i], SEED_PASSWORD);
        }
        if (token) {
            tokens.push(token);
        }
    }
    if (tokens.length < count * 0.9) {
        throw new Error(`only ${tokens.length} of ${count} logins succeeded`);
    }
    return tokens;
}
