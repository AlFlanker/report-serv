import { afterRenderEffect, Directive, ElementRef, inject, input } from '@angular/core';

/** NG-ZORRO owns the focusable input inside its date picker and select. */
@Directive({ selector: '[appFieldFeedback]' })
export class FieldFeedbackDirective {
  readonly message = input<string | undefined>(undefined, { alias: 'appFieldFeedback' });
  readonly messageId = input.required<string>({ alias: 'feedbackId' });
  private readonly element = inject<ElementRef<HTMLElement>>(ElementRef);

  constructor() {
    afterRenderEffect(() => {
      const control = this.element.nativeElement.querySelector('input');
      if (!control) return;
      control.setAttribute('aria-required', 'true');
      if (this.message()) {
        control.setAttribute('aria-invalid', 'true');
        control.setAttribute('aria-describedby', this.messageId());
      } else {
        control.removeAttribute('aria-invalid');
        control.removeAttribute('aria-describedby');
      }
    });
  }
}
