# fieldtest4 引継ぎ

基準 `5cb6d612`、旧APKのソース `012fc38d`。分割していないZIPのSHA-256一覧6件を照合。[2×1採用素材](fieldtest3-widget/README.md) を保存。SEC連絡先を設定と初回ウィザードの監視市場・通信項目から編集できる。端末内の既存 `SecAccess` に保存し、WebViewには設定済みかどうかだけを渡す。省略と後日の編集が可能。保存でウィザードは閉じない。

東証・米国の候補抽出と通知につながる購入上限は10万円固定。入力値の保存先はなく、5万円・20万円の変更は成立しない。複数の判定経路に及ぶ改修を保留し、設定とウィザードの表示を10万円固定とした。チャートは期間別の照合済み時系列が端末にないため未接続。[前回通知回帰](https://github.com/osawamas/value-hunter-ai/actions/runs/47895952976) はAPI 28・34・35で合格。

旧fieldtest3の証明書は `aad6e08742b80c5d98e2afc535e7e1ba6cc690e5156654e052f6239279dabbcb`。対応する一時鍵が利用できないため別パッケージのfieldtest4で配布し、旧データを維持する。以降は所有者管理の鍵で最初の配布APKを署名し、同一アプリID・同一鍵で更新する。信頼済みブランチの手動CIで `isolated_device_test=true` と `stable_fieldtest_signing=true` を選択し、Actions Secretsの `VH_FIELDTEST_KEYSTORE_BASE64`、`VH_FIELDTEST_KEYSTORE_PASSWORD`、`VH_FIELDTEST_KEY_PASSWORD`、`VH_FIELDTEST_KEY_ALIAS` と、変数 `VH_FIELDTEST_CERT_SHA256` を設定する。証明書不一致時は公開前に停止する。今回の一時署名版を別の鍵で上書きすることもできない。
