import { Component, inject } from '@angular/core';
import { ActivatedRoute } from '@angular/router';

@Component({
  selector: 'app-placeholder-page',
  template: `<h1>{{ title }}</h1>
    <p>This page is not yet available.</p>`,
})
export class PlaceholderPage {
  protected readonly title = inject(ActivatedRoute).snapshot.title;
}
