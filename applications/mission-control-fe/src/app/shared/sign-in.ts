import { ChangeDetectionStrategy, Component, inject, signal } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { errorMessage } from '../core/errors';
import { saveAccessToken } from '../core/hermes-api';
import { StoreContext } from '../core/store/store-context';

/** Takes the place of the whole shell while the backend refuses this browser. */
@Component({
  selector: 'mc-sign-in',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [FormsModule],
  template: `
    <main class="scrim">
      <form class="modal" (ngSubmit)="submit()">
        <h1 class="panel-h">mission control — sign in</h1>
        <div class="modal-b">
          <p class="dim">
            This dashboard controls the Docker host it runs on. Run <code>./mc token</code> on that
            host to print the access token. This browser remembers it.
          </p>
          <div class="field">
            <label for="mc-token">access token</label>
            <input id="mc-token" name="token" class="input" type="password" required
                   autocomplete="current-password" aria-describedby="mc-token-error"
                   [ngModel]="token()" (ngModelChange)="token.set($event)" />
          </div>
          <p id="mc-token-error" role="alert">{{ error() }}</p>
          <div class="modal-actions">
            <button class="btn primary" type="submit" [disabled]="busy() || !token().trim()">sign in</button>
          </div>
        </div>
      </form>
    </main>
  `,
  styles: `
    h1 { margin: 0; }
    [role=alert] { color: var(--red); min-height: 1.4em; }
  `,
})
export class SignIn {
  private readonly ctx = inject(StoreContext);

  protected readonly token = signal('');
  protected readonly error = signal('');
  protected readonly busy = signal(false);

  protected async submit(): Promise<void> {
    const token = this.token().trim();
    if (!token || this.busy()) return;
    this.busy.set(true);
    this.error.set('');
    try {
      if (await this.ctx.api.accepts(token)) {
        saveAccessToken(token);
        this.restart();
      } else {
        this.error.set('that token was not accepted');
      }
    } catch (e) {
      this.error.set(`could not sign in: ${errorMessage(e)}`);
    } finally {
      this.busy.set(false);
    }
  }

  /** A reload rather than unlocking in place: every store already gave up on its first load. */
  protected restart(): void {
    location.reload();
  }
}
