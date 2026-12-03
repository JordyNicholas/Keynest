// Disposable browser fixtures only (#328). Puppeteer's actionability checks (visible, enabled, stable box) pass while
// a clip-revealing ancestor (details::details-content or a Material expansion panel) still covers the element's
// centre, so a click there can land on the clip. Wait until a hit-test at the centre reaches the element, scrolling it
// into view inside the poll because it may render only after the wait starts. Uses the page's default timeout.
export async function waitHitTestable(page, selector) {
  await page.waitForFunction(selector => {
    const element = document.querySelector(selector);
    if (!element || element.disabled) return false;
    const bounds = element.getBoundingClientRect();
    if (bounds.width === 0 || bounds.height === 0) return false;
    if (bounds.top < 0 || bounds.left < 0 || bounds.bottom > innerHeight || bounds.right > innerWidth) {
      element.scrollIntoView({ block: 'center', inline: 'nearest' });
      return false;
    }
    const hit = document.elementFromPoint(bounds.left + bounds.width / 2, bounds.top + bounds.height / 2);
    return !!hit && element.contains(hit);
  }, { polling: 'raf' }, selector);
}

/** Fixed category only, for click diagnostics: whether an on-screen element is covered at its centre. */
export async function coveredAtCentre(page, selector) {
  try {
    return await page.evaluate(selector => {
      const element = document.querySelector(selector);
      if (!element) return false;
      const bounds = element.getBoundingClientRect();
      const hit = document.elementFromPoint(bounds.left + bounds.width / 2, bounds.top + bounds.height / 2);
      return !hit || !element.contains(hit);
    }, selector);
  } catch { return false; }
}
