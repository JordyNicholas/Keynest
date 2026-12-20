import { Component, computed, input } from '@angular/core';
import { SiteRulesLookup, siteRulesDifferences } from './site-rules';

/** What a listed site's published rules mean for this item (ADR-0030 §3), in plain words. */
@Component({
  selector: 'kn-site-rules-note',
  template: `
    @if (lookup(); as data) {
      @if (data.site; as site) {
        <div class="site-rules-note" role="note">
          @switch (data.status) {
            @case ('APPLIED') {
              <p>{{ site.domain }} publishes its own password rules, so Keynest uses them for this item instead of
                your account rules.</p>
              @if (differences().length) {
                <p>Compared with your account rules:</p>
                <ul>@for (line of differences(); track line) { <li>{{ line }}</li> }</ul>
              }
              @if (weaker()) {
                <p>Some of these are weaker than your account rules, because the site does not accept more. You can
                  turn site rules off in Account settings.</p>
              }
            }
            @case ('LISTED_SITE_WINS') {
              <p>{{ site.domain }} publishes its own password rules, so Keynest uses them for this item instead of the
                rules you entered.</p>
            }
            @case ('SWITCHED_OFF') {
              <p>{{ site.domain }} publishes its own password rules, but site rules are turned off in Account
                settings, so your account rules apply.</p>
            }
            @case ('CANNOT_APPLY') {
              <p>{{ site.domain }} publishes its own password rules, but no password can meet them together with your
                account rules, so your account rules apply.</p>
            }
          }
          <p class="site-rules-source">Site rules from the shared password-manager list, copy dated {{ site.dataset }}.</p>
        </div>
      }
    }
  `,
  styles: `
    .site-rules-note { border-left: 3px solid var(--kn-color-info); padding: 0.25rem 0 0.25rem 0.75rem; }
    .site-rules-note p { margin: 0.25rem 0; }
    .site-rules-note ul { margin: 0.25rem 0; padding-left: 1.25rem; }
    .site-rules-source { font-size: 0.875rem; color: var(--kn-color-muted); }
  `,
})
export class SiteRulesNoteComponent {
  readonly lookup = input<SiteRulesLookup | null>(null);
  /** Account rules that gave way to the site, other than which characters are allowed, which is not weaker as such. */
  readonly weaker = computed(() => (this.lookup()?.notKept ?? []).some(field => field !== 'characterSets'));
  readonly differences = computed(() => {
    const lookup = this.lookup();
    return lookup ? siteRulesDifferences(lookup) : [];
  });
}
