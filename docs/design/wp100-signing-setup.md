# WP100 Titanの初回固定署名セットアップ

WP100 Titanは未導入なので、新しい固定鍵で始められる。Huaweiの既存インストールには手を加えない。

1. 管理者のPCで専用ディレクトリを作り、ローカルの端末で `keytool -genkeypair -storetype PKCS12 -keystore valuehunter-wp100.p12 -alias wp100 -keyalg RSA -keysize 3072 -validity 10000` を実行する。強いパスワードを設定し、鍵ファイルは暗号化した保管場所へバックアップする。秘密鍵はリポジトリに置かない。
2. リポジトリの **Settings → Secrets and variables → Actions → Secrets** で次を登録する。キーストアは改行なしのBase64で登録する。管理端末のBashでGitHub CLIに管理者としてログイン済みなら、`base64 < valuehunter-wp100.p12 | tr -d '\n' | gh secret set VH_FIELDTEST_KEYSTORE_BASE64 --repo osawamas/value-hunter-ai` で、値を画面に出さず設定できる。
   - `VH_FIELDTEST_KEYSTORE_BASE64` — PKCS12ファイルのBase64
   - `VH_FIELDTEST_KEYSTORE_PASSWORD` — キーストアのパスワード
   - `VH_FIELDTEST_KEY_PASSWORD` — PKCS12の鍵パスワード。keytoolで作成した場合は通常ストアと同じ
   - `VH_FIELDTEST_KEY_ALIAS` — `wp100`
3. `keytool -list -v -alias wp100 -keystore valuehunter-wp100.p12` で公開証明書のSHA-256を確認し、コロンを取り除いた小文字64桁を **Actions → Variables** の `VH_FIELDTEST_CERT_SHA256` に登録する。
4. Actionsの **Build Tarikihonganji verified branded APK** を開く。Draft PR #163のブランチ `chatgpt/fieldtest10-formal-coverage-20261210` を選び、`stable_fieldtest_signing` をオンにして実行する。成果物名に `update-wp100trial4` が付き、同梱の `CERT_SHA256.txt` が手順3のピンと一致したAPKをWP100に最初に導入する。
5. 今後は同じアプリID `jp.valuehunter.privatewatch.wp100trial4` と同じ鍵を使う。更新時は同じ証明書と増加したversionCodeを照合する。Huaweiに入っているAPKの証明書が異なる場合は削除・初期化・上書きを行わない。旧秘密鍵はAPKから復元できない。

## Macでの操作

1. FinderでAndroid Studioを確認し、ターミナルで `/usr/libexec/java_home -V` を実行する。標準位置にインストールしたAndroid StudioのJDKを使う場合は、次のように作成する。アプリを別の場所に置いた場合はパスを合わせる。作業フォルダはクラウド同期の対象外とし、作成後に暗号化バックアップを取る。
   ```sh
   mkdir -m 700 "$HOME/vh-signing"
   cd "$HOME/vh-signing"
   umask 077
   "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool" \
     -genkeypair -storetype PKCS12 -keystore valuehunter-wp100.p12 \
     -alias wp100 -keyalg RSA -keysize 3072 -validity 10000
   ```
   JDKが既にPATHにある場合は上の長いパスを `keytool` で置換できる。同名ファイルがある場合は先に既存鍵と証明書を照合する。
2. GitHub CLIが使える場合は、上記のBase64パイプで登録する。ブラウザのGitHub設定画面で登録する場合は、Macのターミナルで `base64 -i valuehunter-wp100.p12 | tr -d '\n' | pbcopy` を実行し、`VH_FIELDTEST_KEYSTORE_BASE64` の値欄へ直接ペーストして保存する。直後に `printf '' | pbcopy` でクリップボードを空にする。残り3つのSecretsも同じ設定画面で登録する。
3. 証明書SHA-256は、同じ `keytool` の `-exportcert` で公開証明書だけをストリームして取得する。
   ```sh
   "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool" \
     -exportcert -alias wp100 -keystore valuehunter-wp100.p12 \
     | shasum -a 256
   ```
   表示された先頭64桁をActionsの変数に入力する。署名付きActions成果物の `CERT_SHA256.txt` と比較する。
4. Macで成果物を解凍し、固定署名付きAPKをWP100 Titanへ転送する。端末でAPKを開き、必要なら転送に使用したアプリだけ「不明なアプリのインストール」を許可し、導入後に元に戻す。起動、通信許可、候補一覧、通知、診断コピー、診断ZIP共有を確認する。Huaweiのアプリには操作しない。

### Macターミナル用の一括手順

管理者として `gh auth login` 済みで、Android Studioを標準位置に入れたMacのターミナルに貼り付ける。初回に作った鍵が存在する場合は同じ鍵を再利用する。途中でエラーになった場合は、鍵を残したまま原因を修正して再実行する。

```bash
/bin/bash <<'VH_SETUP'
set -euo pipefail
umask 077
repo=osawamas/value-hunter-ai
branch=chatgpt/fieldtest10-formal-coverage-20261210
keytool="/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool"
keydir="$HOME/vh-signing"
mkdir -p "$keydir"
chmod 700 "$keydir"
cd "$keydir"
if [[ ! -f valuehunter-wp100.p12 ]]; then
  "$keytool" -genkeypair -storetype PKCS12 -keystore valuehunter-wp100.p12 \
    -alias wp100 -keyalg RSA -keysize 3072 -validity 10000 </dev/tty
fi
cert=$("$keytool" -exportcert -alias wp100 -keystore valuehunter-wp100.p12 </dev/tty | shasum -a 256 | awk '{print $1}')
[[ "$cert" =~ ^[0-9a-f]{64}$ ]]
IFS= read -rs -p 'PKCS12パスワード: ' pkcs12_password </dev/tty
printf '\n' >/dev/tty
[[ -n "$pkcs12_password" ]]
base64 -i valuehunter-wp100.p12 | tr -d '\n' | gh secret set VH_FIELDTEST_KEYSTORE_BASE64 -R "$repo"
printf %s "$pkcs12_password" | gh secret set VH_FIELDTEST_KEYSTORE_PASSWORD -R "$repo"
printf %s "$pkcs12_password" | gh secret set VH_FIELDTEST_KEY_PASSWORD -R "$repo"
unset pkcs12_password
printf %s wp100 | gh secret set VH_FIELDTEST_KEY_ALIAS -R "$repo"
gh variable set VH_FIELDTEST_CERT_SHA256 -R "$repo" --body "$cert"
printf '%s\n' "$cert" > expected-cert.sha256
gh workflow run build-tarikihonganji-v066-manual.yml -R "$repo" --ref "$branch" -f stable_fieldtest_signing=true
VH_SETUP
```

Actionsが成功したら、`update-wp100trial4` が付く成果物を解凍する。ターミナルで解凍先に移動し、次を実行する。Android SDKの保存位置を変更している場合はパスを合わせる。

```bash
/bin/bash <<'VH_VERIFY'
set -euo pipefail
apk=android-private/app/build/outputs/apk/debug/app-debug.apk
signer=$(find "$HOME/Library/Android/sdk/build-tools" -name apksigner -type f | sort | tail -1)
expected=$(cat "$HOME/vh-signing/expected-cert.sha256")
actual=$("$signer" verify --print-certs "$apk" | awk -F': ' '/certificate SHA-256 digest:/ {print $2}')
test "$actual" = "$expected"
test "$(cat apk-provenance/CERT_SHA256.txt)" = "$expected"
shasum -a 256 -c apk-provenance/APK_SHA256.txt
printf '%s\n' 'WP100用の固定署名とAPKのハッシュが一致しました'
VH_VERIFY
```
