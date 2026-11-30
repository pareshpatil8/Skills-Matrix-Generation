import { environment } from './environment';

it('points at the versioned API', () => expect(environment.apiBaseUrl).toBe('/api/v1'));
