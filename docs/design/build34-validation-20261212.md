# Build 34 米国株集中改善

基準 fd8d2e25、アプリ実装 a83d9277・727c88a4、実データ再生修正 57e5350c。Draft PR #163。mainマージなし、追加サービス契約なし。Build33統合ZIPの試作と既存の凍結入力比較を再利用した。

## 変更
- EPS増益の経路を独立化。複数年のEPS、前期EPSに対するPER、営業CFの継続性が裏付ける場合に、純資産と株数を使わず第一段階の割安を評価できる。負のFCF、確認済みの悪材料と指標矛盾を使って除外し、投資上限・既存上位段階は維持する。
- 非該当は、赤字・営業CF/FCF赤字・売上減に、高いPSR/PBRがそろった場合へ拡張。株価下落単独や未取得の財務による確定は行わない。
- Build33の日次履歴・蓄積を継続。短期履歴の同日照合を診断に記録する。5年データの自動配信、追加FCFタグの採用、複数株式クラス・株式異動の追加救済は未実装。
- 共有レポートから簡易診断のコピーと開発用ZIPを選択できる。保存済みスナップショットを読み取り、銘柄別JSONLに取得事実、日時、未取得項目、判定状況、記録がある場合の根拠・分割を収録。元の環境変数、認証情報、未加工の設定やログを取り込まない。時刻、ZIP生成時のヒープ、欠けた入力を別記録する。診断概要のコピーは画面下部へ固定。
- 単体381件合格。Debug及び計測APK組み立て成功。最終の通知回帰にはZIP生成・スキーマ確認を追加した。

## APKと署名
[Build34 APK](https://github.com/osawamas/value-hunter-ai/actions/runs/48949156325/artifacts/16605639978) 0.6.24-test-wp100trial4 / Build 34、jp.valuehunter.privatewatch.wp100trial4。保存期限2026-12-19 16:52 JST。PRのビルド元81e28f243752458d6be118171680e5945a8592ec。配布ZIPのAPKを実際に取得して照合済み。
- APK SHA-256 fd710b1851f815104c424fce3db767274822d670ec003abe297aad0ede294db8
- 署名証明書 SHA-256 24e53f489c18abb335f2f12272095089a8a56cd6e48a0c42625d48d76d786f8e
- Build33と同じアプリIDだがCIのテスト署名は異なる。Build31・32は別IDで保持できる。Build33を入れていない端末なら新規導入できる。Build33導入済みの端末はデータ保全を優先する。
- 管理鍵は既存GitHub Actionsの `VH_FIELDTEST_CERT_SHA256`（Variable）と `VH_FIELDTEST_KEYSTORE_BASE64`、`VH_FIELDTEST_KEYSTORE_PASSWORD`、`VH_FIELDTEST_KEY_PASSWORD`、`VH_FIELDTEST_KEY_ALIAS`（Secrets）で設定する。ピン設定済みの同一リポジトリのPRビルドでは管理鍵を毎回検証する。今回の署名付き試作はその条件を満たさず、固定鍵による更新は未検証。既存鍵を再利用できる場合のみ、既にインストールされた同一ID版との署名互換が成立する。
