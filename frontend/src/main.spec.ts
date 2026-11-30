import { bootstrapApplication } from '@angular/platform-browser';

vi.mock('@angular/platform-browser', async (orig) => ({
  ...(await orig<object>()),
  bootstrapApplication: vi.fn(),
}));
const boot = vi.mocked(bootstrapApplication);

beforeEach(() => vi.resetModules());

it('bootstraps the app', async () => {
  boot.mockResolvedValue(undefined as never);
  await import('./main');
  const { App } = await import('./app/app');
  const { appConfig } = await import('./app/app.config');
  expect(boot).toHaveBeenCalledWith(App, appConfig);
});

it('logs a bootstrap failure', async () => {
  const err = new Error('boom');
  boot.mockRejectedValue(err);
  const log = vi.spyOn(console, 'error').mockImplementation(() => undefined);
  await import('./main');
  await vi.waitFor(() => expect(log).toHaveBeenCalledWith(err));
});
