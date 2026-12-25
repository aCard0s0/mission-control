import {
  ChangeDetectionStrategy, Component, computed, effect, inject, input, signal, untracked,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ago, span } from '../core/format';
import { ApiRun } from '../core/hermes-api';
import { AgentProfile } from '../core/models';
import { RunStore, inFlight } from '../core/store/run-store';
import { StatusDot } from '../shared/status-dot';

const POLL_MS = 5_000;

const lines = (text: string): string[] => text.split('\n').map(l => l.trim()).filter(Boolean);

/**
 * The profile's Runs tab: give the agent a prompt without a terminal, follow what became of it,
 * and say what such a run may do. One run is open at a time.
 */
@Component({
  selector: 'mc-agent-runs-panel',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [FormsModule, StatusDot],
  templateUrl: './agent-runs-panel.html',
  styleUrl: './agent-runs-panel.scss',
})
export class AgentRunsPanel {
  readonly agent = input.required<AgentProfile>();
  private readonly agentId = computed(() => this.agent().id);

  private readonly store = inject(RunStore);

  protected readonly ago = ago;
  protected readonly span = span;
  protected readonly inFlight = inFlight;

  /** Null until the first answer, so an empty list is not claimed before one. */
  protected readonly runs = signal<ApiRun[] | null>(null);
  protected readonly open = signal<ApiRun | null>(null);

  protected prompt = '';
  protected readonly starting = signal(false);

  // run settings
  protected readonly efforts = ['low', 'medium', 'high', 'xhigh'];
  protected readonly modes = ['default', 'acceptEdits', 'auto', 'dontAsk', 'plan'];
  protected readonly settingsLoaded = signal(false);
  protected readonly saving = signal(false);
  protected readonly saved = signal(false);
  protected effort = '';
  protected permissionMode = '';
  protected allow = '';
  protected deny = '';

  constructor() {
    // Polls while the tab is on screen: the panel exists only then, and the cleanup also runs
    // when another agent takes its place.
    effect(onCleanup => {
      const id = this.agentId();
      untracked(() => {
        this.runs.set(null);
        this.open.set(null);
        this.settingsLoaded.set(false);
        void this.refresh();
        void this.loadSettings(id);
      });
      const timer = setInterval(() => { if (!document.hidden) void this.refresh(); }, POLL_MS);
      onCleanup(() => clearInterval(timer));
    });
  }

  protected async refresh(): Promise<void> {
    const id = this.agentId();
    const found = await this.store.list(id);
    if (!found || this.agentId() !== id) return;
    this.runs.set(found);
    const open = this.open();
    // the listing has no result, so the open run is read again until it has ended
    if (open && inFlight(open)) await this.load(id, open.runId);
  }

  protected async toggle(run: ApiRun): Promise<void> {
    if (this.open()?.runId === run.runId) { this.open.set(null); return; }
    this.open.set(run);
    await this.load(this.agentId(), run.runId);
  }

  /** Puts the whole run on screen, unless another one or another agent was opened meanwhile. */
  private async load(agentId: string, runId: string): Promise<void> {
    const run = await this.store.get(agentId, runId);
    if (run && this.agentId() === agentId && this.open()?.runId === runId) this.open.set(run);
  }

  protected async start(): Promise<void> {
    const prompt = this.prompt.trim();
    if (!prompt || this.starting()) return;
    this.starting.set(true);
    const started = await this.store.start(this.agentId(), { prompt });
    this.starting.set(false);
    if (!started) return;   // the store has said why, and the prompt is still there to send again
    this.prompt = '';
    await this.refresh();
  }

  protected async cancel(run: ApiRun): Promise<void> {
    if (await this.store.cancel(this.agentId(), run.runId)) await this.refresh();
  }

  private async loadSettings(agentId: string): Promise<void> {
    const found = await this.store.settings(agentId);
    if (found && this.agentId() === agentId) this.show(found);
  }

  protected async saveSettings(): Promise<void> {
    const id = this.agentId();
    this.saving.set(true);
    const saved = await this.store.saveSettings(id, {
      effort: this.effort, permissionMode: this.permissionMode,
      allow: lines(this.allow), deny: lines(this.deny),
    });
    this.saving.set(false);
    if (!saved || this.agentId() !== id) return;
    this.show(saved);
    this.saved.set(true);
    setTimeout(() => this.saved.set(false), 1800);
  }

  private show(settings: { effort: string | null; permissionMode: string | null; allow: string[]; deny: string[] }): void {
    this.effort = settings.effort ?? '';
    this.permissionMode = settings.permissionMode ?? '';
    this.allow = settings.allow.join('\n');
    this.deny = settings.deny.join('\n');
    this.settingsLoaded.set(true);
  }
}
