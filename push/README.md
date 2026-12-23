# Release notifications

The landing page (`site/`, published at <https://librewrist.librestatic.com/>) can notify people
about new versions. GitHub Pages cannot store who asked, so two small pieces do the rest:

- **`src/index.js`**: a Cloudflare Worker with a D1 database. It stores push endpoints and nothing else.
- **`send.mjs`**: run by `.github/workflows/release-push.yml` after each successful "Patcher release". It
  reads the endpoints and sends each one an empty push, once the page offers that release. The service worker then reads it from
  the page (`release.json`), so a push cannot say or link to anything else. Browsers that unsubscribed are deleted, once the push
  service has refused them twice, a minute apart: it can refuse a subscription made seconds ago.

Until the setup below is done, the page hides its notification controls and the workflow does nothing.

## Setup (once)

From the repository root, with the Cloudflare account that holds `librestatic.com` (the free plan is enough to start):

1. Create the keys, outside the repository:
   ```bash
   node push/generate-keys.mjs ~/.local/share/openshm/push-keys
   ```
   Back up that directory. Replacing the key pair later cuts off everyone who subscribed.
2. Create the database, and put the id it prints in `push/wrangler.toml` (`database_id`):
   ```bash
   npx wrangler login
   npx wrangler d1 create librewrist-push
   npx wrangler d1 execute librewrist-push --remote --file push/schema.sql --config push/wrangler.toml
   ```
3. Deploy the worker and give it the admin token:
   ```bash
   npx wrangler deploy --config push/wrangler.toml
   npx wrangler secret put ADMIN_TOKEN --config push/wrangler.toml < ~/.local/share/openshm/push-keys/push-admin-token
   ```
4. Give GitHub Actions the two secrets:
   ```bash
   gh secret set PUSH_ADMIN_TOKEN --repo LibreStatic/LibreWrist < ~/.local/share/openshm/push-keys/push-admin-token
   gh secret set VAPID_PRIVATE_KEY --repo LibreStatic/LibreWrist < ~/.local/share/openshm/push-keys/vapid-private-key
   ```
5. Fill in `vapidPublicKey` in `site/config.js` with what step 1 printed. `api` there is the worker's
   address (`routes` in `push/wrangler.toml`; the deployment creates its DNS record). Commit `site/config.js` and `push/wrangler.toml`.

To test, turn notifications on in the page and run the **Release notifications** workflow by hand. It
notifies every subscriber, so do it before announcing the page.

## Tests

```bash
node --test push/test/*.test.mjs   # Node 24, no dependencies
```

To see the page locally: `scripts/build_site.sh <dir>`, then `python3 -m http.server -d <dir>`.
