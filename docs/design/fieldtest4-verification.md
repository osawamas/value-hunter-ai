# fieldtest4 引継ぎ

基準 `5cb6d612`、旧APKのソース `012fc38d`。分割していないZIPのSHA-256一覧6件を照合。[2×1採用素材](fieldtest3-widget/README.md) を保存。SEC連絡先を設定と初回ウィザードの監視市場・通信項目から編集できる。端末内の既存 `SecAccess` に保存し、WebViewには設定済みかどうかだけを渡す。省略と後日の編集が可能。保存でウィザードは閉じない。

東証・米国の候補抽出と通知につながる購入上限は10万円固定。入力値の保存先はなく、5万円・20万円の変更は成立しない。複数の判定経路に及ぶ改修を保留し、設定とウィザードの表示を10万円固定とした。チャートは期間別の照合済み時系列が端末にないため未接続。[前回通知回帰](https://github.com/osawamas/value-hunter-ai/actions/runs/47895952976) はAPI 28・34・35で合格。

旧fieldtest3の証明書は `aad6e08742b80c5d98e2afc535e7e1ba6cc690e5156654e052f6239279dabbcb`。対応する一時鍵が利用できないため別パッケージのfieldtest4で配布し、旧データを維持する。以降は所有者管理の鍵で最初の配布APKを署名し、同一アプリID・同一鍵で更新する。信頼済みブランチの手動CIで `isolated_device_test=true` と `stable_fieldtest_signing=true` を選択し、Actions Secretsの `VH_FIELDTEST_KEYSTORE_BASE64`、`VH_FIELDTEST_KEYSTORE_PASSWORD`、`VH_FIELDTEST_KEY_PASSWORD`、`VH_FIELDTEST_KEY_ALIAS` と、変数 `VH_FIELDTEST_CERT_SHA256` を設定する。証明書不一致時は公開前に停止する。今回の一時署名版を別の鍵で上書きすることもできない。

## 配布対象APKと検証結果

[GitHub Actionsの署名付きBuild 30](https://github.com/osawamas/value-hunter-ai/actions/runs/47900749613/artifacts/16094904432) を実機確認の配布対象とする。期限は **2026年12月15日 04:34 JST**。ソースは `fbd3508d2917878fc640babb4b0bc8811871bdb2`。APKのSHA-256は `d4dd5eb9ddb8b154e089cad543004716201622abec65fba55092cf6ab625676e`。署名証明書のSHA-256は `a11e12e94ab7cdaf11aa28ea66bdb4b7e9afe9c8083f59484b83a5e2876863a9`。

成果物を取得し、APKのSHA-256・署名・アプリID `jp.valuehunter.privatewatch.fieldtest4`・版番号・最低API 26を確認した。正式2×1素材、黄金エンブレム、スプラッシュとSEC設定の画面アセットは、同梱バイトをソースと照合した。CI署名は旧fieldtest3と異なる。復旧中に別ブランチへ保存されたローカルビルド `1d1b91eb` も同じアプリIDで署名が異なるため、実機には上記のActions成果物だけを使う。

ローカルの単体テスト291件、署名付き組立、4画面寸法での設定・ウィザードのSEC導線と設定済み表示に合格。前回APKの通知回帰はAPI 28・34・35ですべて合格。今回PRの[画面CI](https://github.com/osawamas/value-hunter-ai/actions/runs/47900941837) と[通知CI](https://github.com/osawamas/value-hunter-ai/actions/runs/47900941737) はジョブ起動前に `startup_failure` で終了した。対象実機での2×1表示・タップ起動、メール保存後の再起動確認、今回APKの通知回帰は未検証。追加費用0円。
