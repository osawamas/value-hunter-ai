# 2026年12月8日 採用UI復元の検収

復元の初回実装は `8ec0e928`。実機確認用のソースは `788b606f05dbad85e92d6e012df2fe3ea1f68a58`。2分割ZIPを同一ディレクトリへ展開し、同梱指示書と単体指示書がバイト一致すること、[受領時のSHA-256一覧](ui-restore-20261208-SHA256SUMS.txt) の37項目がすべて一致することを確認した。

正式エンブレムは [受領したWebP原本](../../android-private/app/src/main/assets/VH_OFFICIAL_GOLD_EMBLEM_20261208.webp) をそのまま保存した。SHA-256は `84849ff62b3008de1d4be3ea561894f0cb056b9940bb4a2ac472f076a63bbbb7`。ランチャーPNGは透過と縦横比を保持して縮小し、ウィジェットと画面内のエンブレムはこのWebPから描画する。Androidの通知小アイコンは既存の単色リソースを使う。実機確認済みの演出を維持するため、Android用スプラッシュの既存アセットは基準コミットとバイト一致を確認した。

| 画面・部品 | 参照原本 | 主な実装ファイル | 比較画像・確認状況 |
| --- | --- | --- | --- |
| スプラッシュ | VH_splash_cinematic_v3.html | SplashActivity.java、brand_cinematic.html | [初回のAPI 28・35の縦横キャプチャ](https://github.com/osawamas/value-hunter-ai/actions/runs/47885271877)。実機再確認待ち |
| ホームとヘッダー | VH_UI_Prototype_04.html、ヘッダーUI仕様書 | MainActivity.java、BrandHeader.java | [仕様書とAPI 28の初回比較](ui-restore-20261208/home-api28-reference.webp)、[縦横の初回比較](ui-restore-20261208/home-api28-orientations.webp)。初回の横表示では監視盤が画面下に押し出されたため、短い画面でヘッダーを縮めて監視盤を前に配置した。[修正後のAPI 28・35の横表示](ui-restore-20261208/home-landscape-final.webp) で工程が見えることを確認した。一部の状態文は折り返され、メーター全体の表示にはスクロールが必要。実機の余白、横画面の配置、フォントは未承認 |
| 工程と市場メーター | 処理工程インジケーター提案B案、市場監視ダッシュボードB案 | MainActivity.java、BrandMarketGauge.java | ホームキャプチャに含む。通信中の全段階とパルス仕様は未検収 |
| 三段階の結果 | 株式市場監視ダッシュボードB案 | MainActivity.java | ホームキャプチャに含む。段階ごとの絞り込みは未実装 |
| 通知履歴、診断 | 未来型株式監視ダッシュボードC案、システムモニターC案 | RecentAlertsActivity.java、DebugDiagnosticsActivity.java | 既存履歴と診断への導線を維持。画面比較は未実施 |
| 初期設定 | VH_UI_Prototype_04.htmlの4項目 | MainActivity.java | ホームとヘッダーメニューから起動。保存と再表示の実機検証、初回自動起動、予算編集は未完了 |
| サイネージ | ネオン輝く株式監視司令室、VH_UI_Prototype_04.html | MainActivity.java | 実状態とスリープ防止を接続。全画面レイアウトの復元と実機検証は未完了 |
| ナビ、銘柄詳細 | VH_UI_Prototype_04.html | BrandNav.java、CurrentCandidatesActivity.java | 既存の主要導線を維持。7導線と銘柄詳細の期間切替・検索は未完了 |
| アイコンと2×1 | 正式黄金エンブレム、アイコンデザイン提案 | launcher_exact.png、launcher_foreground.png、BrandLaunchWidget.java、brand_widget_info.xml | 透過、寸法と元ファイルをビルドで検査。ランチャーとウィジェット実機表示は未確認 |

市場データの再取得や判定条件の変更は行っていない。今回の判定率計測は対象外。独立パッケージ `jp.valuehunter.privatewatch.fieldtest2` で旧インストールと保存データを維持する。データや設定はパッケージ間で共有しない。同じパッケージを次回更新する場合は署名の照合が必要。実機とユーザーの承認を経て完成を判断する。

## 初回CIの記録（比較用）

[Build 30・0.6.24-test-fieldtest2](https://github.com/osawamas/value-hunter-ai/actions/runs/47885276702/artifacts/16087499145)。保存期限は2026年12月15日 03:00 JST。ダウンロードした成果物のソースコミット、署名、APKのSHA-256を検証済み。APKのSHA-256は `23334f2e34b87ed4b8452f60cb85975c43a9ca0157ea402fcac3e920e3277c0e`。署名証明書SHA-256は `385ebdc5a6e8d3e21c1b1b24474cd7c09a9237251d724a0a3650a8749dd53abc`。旧fieldtest1の証明書とは一致しない。初回UI CIはAPI 28で合格、API 35でUI階層ファイルの取得に失敗した。通知CIは旧バナー照合で失敗し、原本の黄金エンブレムを検査するよう更新した。

## 配布対象の実機確認用APK

[横画面修正済み Build 30・0.6.24-test-fieldtest2](https://github.com/osawamas/value-hunter-ai/actions/runs/47886466687/artifacts/16089447329)。保存期限は2026年12月15日 03:06 JST。ダウンロードして照合したAPKのSHA-256は `e25a7209b98ebfc9dc197e797a232b504a7b91eaf0773f1fb2ce693bc29271e2`。証明書のSHA-256は `6038e2e251ff4c9c340ca0333504484afcc3195bb91f795d51ed65bf1dc3a284`。旧版はそのままにし、実機確認にはこの成果物を使用する。初回CIの同名パッケージは署名が異なるため、配布対象から外す。

Android単体テスト291件に合格。画面階層取得の修正後、[API 28・35の縦横スモーク](https://github.com/osawamas/value-hunter-ai/actions/runs/47886031608) に合格した。横画面ビューポート修正後もAPI 28・35の縦横スモークに合格した。[最新UI CI](https://github.com/osawamas/value-hunter-ai/actions/runs/47886483706)。通知検証は [最新通知CI](https://github.com/osawamas/value-hunter-ai/actions/runs/47886483651)。追加費用0円。

通知回帰の [修正済み検査](https://github.com/osawamas/value-hunter-ai/actions/runs/47886158815) はAPI 28・34・35で合格。横画面レイアウト修正後のAPI 34再実行は、CIランナーのAndroid SDKイメージのZIP展開エラーにより通知検証の開始前に停止した。エミュレーターの検証とは別に、対象実機でウィザード保存・再表示、ホームとサイネージの縦横表示、2×1ウィジェットとランチャー、消灯時の通知・履歴をまとめて確認する。
