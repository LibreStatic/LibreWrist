// Creates the VAPID key pair and the admin token. Writes the two secrets to files in the given
// directory (outside the repository) and prints only the public key.
// Usage: node push/generate-keys.mjs <dir>
import { generateKeyPairSync, randomBytes } from "node:crypto";
import { mkdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";

const dir = process.argv[2];
if (!dir) {
  console.error("usage: node push/generate-keys.mjs <dir>");
  process.exit(1);
}
const { d, x, y } = generateKeyPairSync("ec", { namedCurve: "P-256" }).privateKey.export({ format: "jwk" });
mkdirSync(dir, { recursive: true, mode: 0o700 });
// "wx" refuses to replace existing keys: a new pair would cut off every subscriber.
writeFileSync(join(dir, "vapid-private-key"), d, { mode: 0o600, flag: "wx" });
writeFileSync(join(dir, "push-admin-token"), randomBytes(32).toString("base64url"), { mode: 0o600, flag: "wx" });
const point = Buffer.concat([Buffer.from([4]), Buffer.from(x, "base64url"), Buffer.from(y, "base64url")]);
console.log(`vapidPublicKey: "${point.toString("base64url")}"`);
