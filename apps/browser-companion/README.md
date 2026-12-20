# Keynest browser companion

A small Manifest V3 extension for Chrome, Edge and Firefox (ADR-0032). Press its button on a website's sign-up or
change-password page and it reads the password rules the page declares, then hands them to your Keynest Manager Web,
where you confirm them with **Use these rules for this item**.

- It runs only when you press its button, on that tab only, and reads only the top page.
- It reads each visible password field's `passwordrules`, `minlength` and `maxlength`, and its form's name. It never
  reads what you type, never fills a field and never submits a form.
- It makes no network call and holds no Keynest token or password. All Keynest work happens in Manager Web.
- It asks for `activeTab`, `scripting` and `storage`, and for your Manager Web address when you save it in the options.

It needs Chrome or Edge 121, or Firefox 128, or later, and works with Manager Web from the release that includes
ADR-0032 build step 2 (#556).

## Install (by hand)

Download `keynest-companion-<version>.zip` from the Keynest release on GitHub, check it against its line in the
release's `SHA256SUMS.txt`, then unzip it.

- **Chrome or Edge:** open `chrome://extensions` (or `edge://extensions`), turn on **Developer mode**, choose
  **Load unpacked** and pick the unzipped folder.
- **Firefox:** open `about:debugging#/runtime/this-firefox`, choose **Load Temporary Add-on** and pick `manifest.json`
  in the unzipped folder. Firefox removes it when it restarts.

Then open the extension's options, enter the address where you open Manager Web (for example
`https://keynest.example.com/`) and allow the permission your browser asks for.

## Develop

```sh
npm ci
npm run check     # type-check and run the fixture-page tests in Chromium
npm run package   # build dist/ and release/keynest-companion-<version>.zip with its SHA-256
```

Set `CHROME_BIN` to an installed Chrome for the tests, or run `npx playwright install chromium` once to use Playwright's own Chromium.
