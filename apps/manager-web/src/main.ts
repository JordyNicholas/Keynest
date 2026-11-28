import { installVerificationFragmentCapture } from './app/auth/verification-fragment';
import { bootstrapApplication } from '@angular/platform-browser';
import { appConfig } from './app/app.config';
import { AppComponent } from './app/app.component';

if (installVerificationFragmentCapture()) {
  bootstrapApplication(AppComponent, appConfig)
    .catch(() => { document.body.textContent = 'Keynest could not start. Reload this page to try again.'; });
} else {
  document.body.textContent = 'This verification link could not be cleared safely. Close this tab and open the link again in a browser that permits history changes.';
}
