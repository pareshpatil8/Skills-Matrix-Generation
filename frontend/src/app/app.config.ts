import { provideHttpClient, withInterceptors } from '@angular/common/http';
import { ApplicationConfig, provideBrowserGlobalErrorListeners } from '@angular/core';
import { provideRouter } from '@angular/router';
import { routes } from './app.routes';
import { authInterceptor } from './auth.interceptor';
import { requestIdInterceptor } from './request-id.interceptor';

export const appConfig: ApplicationConfig = {
  providers: [
    provideBrowserGlobalErrorListeners(),
    provideRouter(routes),
    // Angular's default XSRF cookie/header (XSRF-TOKEN / X-XSRF-TOKEN) already match T05; the test pins them.
    provideHttpClient(withInterceptors([requestIdInterceptor, authInterceptor])),
  ],
};
