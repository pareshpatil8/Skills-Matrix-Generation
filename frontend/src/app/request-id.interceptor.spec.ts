import { HttpClient, provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { requestIdInterceptor } from './request-id.interceptor';

it('adds a fresh X-Request-Id to every request', () => {
  TestBed.configureTestingModule({
    providers: [
      provideHttpClient(withInterceptors([requestIdInterceptor])),
      provideHttpClientTesting(),
    ],
  });
  const http = TestBed.inject(HttpClient);
  const ctl = TestBed.inject(HttpTestingController);
  http.get('/a').subscribe();
  http.get('/b').subscribe();
  const [a, b] = [ctl.expectOne('/a'), ctl.expectOne('/b')].map((r) =>
    r.request.headers.get('X-Request-Id'),
  );
  expect(a).toMatch(/^[0-9a-f-]{36}$/);
  expect(b).toMatch(/^[0-9a-f-]{36}$/);
  expect(a).not.toBe(b);
});
