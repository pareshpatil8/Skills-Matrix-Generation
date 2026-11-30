import { TestBed } from '@angular/core/testing';
import { AccessDeniedPage } from './access-denied-page';

it('says access is denied', () => {
  const f = TestBed.createComponent(AccessDeniedPage);
  f.detectChanges();
  expect(f.nativeElement.querySelector('h1').textContent).toBe('Access denied');
  expect(f.nativeElement.textContent).toContain('You do not have permission to view this page.');
});
