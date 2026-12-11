# 最小情報での米国株評価

Draft PR #163。基準 f0b10786。実装 595af36d、c08bb0b2。単体試験 5fe8dde9。mainへのマージなし。追加サービスの契約なし。

## 正式判定への接続

- 既存の厳格・柔軟・直接EPS判定を先に実行し、その後の正式未判定だけを処理する。根拠と信頼度を別々に記録する。買付予算と既存メーターへの経路は共通。
- 株数不要経路では、同一取引日・終値と照合した1年の株価比、同じ提出書類の年次売上と営業CFの比較を使う。株価20%以上の下落、売上維持、営業CF20%以上増加かつ営業CFマージン8%以上・改善を確認する。確認済みの重大リスク、比較期間内の株式分割、既知の指標矛盾を除く。赤字の場合は正のFCFも要求する。上位2段階の実証は未実施のため、この経路は第一段階。売上とCFは同じ開示からの相補指標として扱い、価格履歴がもう一系統の根拠となる。
- 割安非該当経路では実績・正常化PERとFCF倍率の一致を求める。二つのPERは利益水準の持続性確認。負の純資産はリスクとして記録し、確認済みの倍率に基づく非該当評価まで停止させない。拡大中の売上・営業CF、確認済み開示リスク、優先株、反対方向の倍率がある場合は保留する。
- 株価履歴経路は同日付の検証済み us-valuation-history.json を使用する。通常配布ビルドに更新済み履歴を配信する処理は未実装。履歴なしでも既存経路および倍率経路は稼働する。
- 日本株・EDINET正式接続、初回取得時間短縮、上位二段階への新規経路は後続。正式判定率の全市場測定と端末実測は別工程。株式異動の確認、10万円予算、UI・通知仕様は維持。

## 実データ

2026-12-10、24銘柄、終値24、1年価格履歴24。SEC Company Facts、Alpaca SIP終値・株式異動、Frankfurter同日為替を取得し、同一入力・同一Java判定で新経路の有無のみを比較した。最初の有効比較は20/24 (83.33%)から20/24、三段階1/0/1から1/0/1、既存評価の消失0、新規割安・非該当とも0。SEC・為替等受信89,629,253バイト、取得19,561ms、比較内再取得0、スクリーン計測39ms・7ms（単発、ウォームアップ差を含む）。全市場の結果には使わない。

- AAL は営業CF倍率2.52倍と売上倍率0.14倍を計算できるが、赤字、負の純資産、営業CF悪化、PER69.53倍という矛盾が残る。
- DELL は負の純資産だが実績PER37.54倍、正常化PER50.69倍、FCF倍率25.16倍という非該当方向の根拠がある。これを受け、負の純資産による一律保留を非該当経路から分離した。
- ETSY は実績PER46.33倍に対しFCF倍率10.46倍で、非該当の一致がない。ABNB は企業全体の株数に依存しない経路にも採用基準を満たさなかった。
- 原本の再取得は省略した。最初の2回は為替サービスの通信障害。完全に同日付で照合できる FRED DEXJPUS を代替として追加し、SEC連絡先を為替リクエストに送らないよう修正した。成功回では Frankfurter を使用した。

[初回の有効比較](https://github.com/osawamas/value-hunter-ai/actions/runs/48789434462/artifacts/16524825835)。

## 検証と実機

単体377件成功、0失敗。画面表示は今回の評価変更の影響を受けない構成だが機器ごとの回帰成否は別に記録する。

固定署名にはリポジトリ管理者が Settings → Secrets and variables → Actions で Variables の VH_FIELDTEST_CERT_SHA256（鍵に対応する公開証明書の小文字64桁）と、Secrets の VH_FIELDTEST_KEYSTORE_BASE64、VH_FIELDTEST_KEYSTORE_PASSWORD、VH_FIELDTEST_KEY_PASSWORD、VH_FIELDTEST_KEY_ALIAS を設定する。次に対象ブランチで Build Tarikihonganji verified branded APK を実行し isolated_device_test と stable_fieldtest_signing を有効にする。過去APKと同じ秘密鍵を利用できる場合のみ既存データを保持した上書きが可能。新規鍵では次回以降の署名を固定できる。鍵・パスワードを公開せず、旧アプリを削除しない。

Huawei API 28・WP100 Titan API 35では、旧版を保持し、該当パッケージ未導入端末で試作を起動する。通信許可・拒否、日米の監視と診断、通知の無音・点灯・重複、再起動後の履歴を確認する。「監視レポート → 端末の詳細診断 → 共有」から、端末・OS・発生時刻と起動または点灯観測行を添付する。

[負の純資産の条件を分離した後の比較](https://github.com/osawamas/value-hunter-ai/actions/runs/48789766628/artifacts/16523964168) でも20/24 (83.33%)から20/24、三段階1/0/1、純増0、消失0。DELLを含め評価表示の変更はない。財務取得時の厳格経路の株数保留3件は、最終未判定4件と重複する別指標。比較時の判定は39ms・9msの単発値。通信量削減・実機高速化は未測定。日本株は同一日の終値3,658件を取得したが財務再判定未実施。

[署名付き試作APK](https://github.com/osawamas/value-hunter-ai/actions/runs/48790150278/artifacts/16525490804) 0.6.24-test-wp100trial3、Build 31、jp.valuehunter.privatewatch.wp100trial3、min API 26。ビルド元PR検証用コミット 35b817947b7ab0d2a86c74afa138ce7622985a9e。保存期限 2026-12-18 22:16 JST。APK SHA-256 8f395b732d883633aa39367a5d083196a57d5bf6f7cee92d960d0f155f4c08db。署名 SHA-256 ff3137cd1f71dcc0a73e5737b66c92a7d14904b53cb97ce04914d24410f5ec4a。今回の証明書は既配布の同ID・Build 31と異なるため上書き不可。署名検査で使用する Android Build Tools 新旧の出力表記に対応した。署名付き試作のCIは合格、固定鍵は未検証。

[通知再試験](https://github.com/osawamas/value-hunter-ai/actions/runs/48789135355) API 28合格、34は archive_repair_prep のInstrumentation接続失敗、35は診断コピーのスクロール検査で失敗。[画面回帰](https://github.com/osawamas/value-hunter-ai/actions/runs/48789135391) API 35合格、28はUI階層取得と撮影に失敗。[米国回帰](https://github.com/osawamas/value-hunter-ai/actions/runs/48790150282) 合格。

署名付き試作と同じソースの[最終画面回帰](https://github.com/osawamas/value-hunter-ai/actions/runs/48790150184)はAPI 28・35合格。[最終通知総合](https://github.com/osawamas/value-hunter-ai/actions/runs/48790150480)はAPI 28・35合格、API 34は post の診断コピーボタンをスクロールで表示できず失敗。配布ZIPから取り出したAPKのSHA-256と署名をクラウド側でも再確認した。
