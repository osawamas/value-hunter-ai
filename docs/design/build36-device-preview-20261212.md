# Build 36 実機公開候補

Draft PR #163。基準はBuild 35の引継ぎ `375213ce`、実装は `a0eec845`。採用済みのUI資産、通知条件、保存形式を継続使用。追加費用0円。mainへのマージなし。

## 上書き更新の条件

Build 36は `jp.valuehunter.privatewatch.wp100trial4`、versionCode 36を使用。固定署名モードはこのIDを強制し、署名証明書が指定のSHA-256と一致した場合に限って更新用APKを公開する。通常のPRのデバッグ成果物には新規インストール専用の名前を付ける。

既存端末の同じIDから更新する場合、端末に入っているAPKの証明書と、それに対応する秘密鍵が必要。配布済みAPKには秘密鍵が含まれない。すでにインストール済みの版は削除せず保存する。旧鍵が確保できない場合は、既存データを保持した上書きは未解決。新しい固定鍵を使った運用は、同じIDが未導入の環境から開始できる。

再開手順は、リポジトリ管理者が Settings → Secrets and variables → Actions に `VH_FIELDTEST_KEYSTORE_BASE64`、`VH_FIELDTEST_KEYSTORE_PASSWORD`、`VH_FIELDTEST_KEY_PASSWORD`、`VH_FIELDTEST_KEY_ALIAS` をSecretsとして登録し、証明書の小文字16進SHA-256を `VH_FIELDTEST_CERT_SHA256` 変数に登録する。監査済みの同じ鍵を継続して管理し、ActionsのAPKビルドを対象ブランチで `stable_fieldtest_signing=true` にして実行する。値をソース、チャット、ログに貼り付けない。

## 修正と検証

- 保存済み米国市場のステータス表示が、相場スナップショットとチェックサムをUIスレッド上で読み込んでいた。表示の照合をバックグラウンドに移し、設定通知をまとめて再描画する。設定保存の完了表示をログ・WorkManager処理より先に返す。旧ANRの停止スタックそのものは未取得。
- 診断ZIPの共有URIと読み取り権限を共有先選択画面にも渡す。共有画面を開けない場合は再試行できる。物理端末の共有先は要確認。
- 利益未確認の米国株でも、同一提出書類・同一期間・同一株数基準で、売上と営業CF、FCF、財務健全性が割引を裏付ける場合、第一段階へ進める。既知の悪材料、株式異動の保留、複数株式クラス、高倍率との矛盾は既存チェックを利用。単体試験で成立、株式分割時保留を確認した。
- 同一入力の実市場比較は従来標本に、SEC公式一覧からルールと独立に選んだ単一クラスの72銘柄を加えて開始した。

[APKビルド](https://github.com/osawamas/value-hunter-ai/actions/runs/48952587847) / [固定署名試行](https://github.com/osawamas/value-hunter-ai/actions/runs/48952735634) / [通知・診断回帰](https://github.com/osawamas/value-hunter-ai/actions/runs/48952587888) / [画面回帰](https://github.com/osawamas/value-hunter-ai/actions/runs/48952587797) / [米国実銘柄比較](https://github.com/osawamas/value-hunter-ai/actions/runs/48952582796)

[新規インストール専用のデバッグAPK](https://github.com/osawamas/value-hunter-ai/actions/runs/48952587847/artifacts/16607577684) 0.6.24-test-wp100trial4 / Build 36。保存期限2026年12月19日17:31 JST。検証済みPR合成コミット `5afd3482c70c31c7fff85f0864bad67e38bea2ec`。APK SHA-256 `2df998b8e61b63b4bdb019cf6e6062dfa0f2dd6f6a847576da00e847e0b23aba`、デバッグ署名証明書SHA-256 `655fb71fe123c1e8b4ed2c153063e6b327e7f9a3c62e23302efee7f72bd563e8`。ダウンロードしてハッシュと署名を検証済み。

固定署名の実行ではキーストア関連4項目と証明書ピンが実行環境に渡らず、更新用APKの発行を停止した。デバッグ成果物での上書きは不可。通知総合回帰はAPI 28合格、API 34・35は診断コピーボタンの可視性検査で失敗。今回のAPI 35は旧入力タイムアウトを出さず診断まで進んだが、全体成功や実機の安定性を確認した状態ではない。回帰ログに表示範囲、ウィンドウフォーカス、ANR情報を追加し、次回に切り分ける。

12月10日、米国160銘柄、終値158、SEC取得エラー0、有効財務入力147。同じ株価・株数・財務で正式86件（53.75%）→86件、追加・消失・昇降格0。予算を含む比較の三段階は4・0・1。保留74件のうち利益・純資産非正35、財務・企業識別不足13、株数不足7、親会社純資産欠落5、優先株4、その他10。全市場の測定ではない。次に非正35件のうち、確認済みの正のFCFと負債・現金を同時に使える銘柄から、未採用経路の適用可能数を調べる。[同一入力の比較成果物](https://github.com/osawamas/value-hunter-ai/actions/runs/48952582796/artifacts/16607901005)
