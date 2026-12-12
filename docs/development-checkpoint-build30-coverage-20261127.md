# Build30 判定可能率の検証引継ぎ

2026年12月9日のAndroid 9和暦互換修正、fieldtest9、JPX実測は [最新の引継ぎ](design/jpx-finance-fieldtest9.md) を参照。

2026年12月8日のJPX財務配信、fieldtest8、Android 9・15の実測は [引継ぎ](design/jpx-finance-fieldtest8.md) を参照。

2026年11月27日（日本時間）。作業ブランチは `integration/valuehunter-flexible-coverage`。起点は #159 の `cfe8b6578972823843158f4336db0b3b2ec94d67`。#158、#160、#161 の公開HEADをローカルで統合し、Androidの修正と無関係なSGX履歴および同時期の資産更新は起点に揃えた。判定集計と通知の実装コミットは `bbd8bdde` と `5ffd69b9`。main と公開PRは未更新。

## 同一取引日の計測

米国はNYSEとNasdaqの取引日付き普通株監視集合。日本は東証プライム、スタンダード、グロースの内国普通株。終値なし、照合待ち、予算外も母集団に残す。予算内率の分母は終値と必要な為替で予算内と確認できた銘柄。財務取得数、厳格判定、追加の柔軟判定、理由別保留、標準閾値での予算内三段階該当を記録する。確定済みの非正値財務は専用の除外理由とし、既存の候補・比較判定は従来の扱いを維持する。端末診断の三段階集計は通知投稿の成功件数とは別に扱う。

アプリは取得・照合後に診断と `no_backup/us-assessment.json` または `no_backup/jpx-assessment.json` を更新する。日本株の端末集計には上場一覧の基準日が含まれる。新規上場・上場廃止の転記状況を確認して分母を固定する。両市場とも実測未計測。2026-11-26の東証日報、2026-11-25の米国終値と為替、Nasdaq Trader銘柄一覧、SEC銘柄一覧・companyfactsへの試行は、この環境の接続プロキシから403を受けた。クラウドの接続はパッケージ取得先などに制限されていた。対象ホストの追加確認は完了せず、設定は適用されていない。取得できた市場全体の一次入力はない。90%達成と旧方式からの実データ増分は未検証。

## オフライン再生

米国は監視処理済みのデバッグ端末から同じ取引日のスナップショットを取得する。処理途中、上場一覧の日付が異なる、終値データのハッシュが異なる、分割照合の版が古い場合は再生を拒否する。JDK 17 と JSON Java 20240303 を使用する。

```bash
app=jp.valuehunter.privatewatch.diagnostic19
adb exec-out run-as "$app" cat no_backup/us-daily-closes.json > us-daily-closes.json
adb exec-out run-as "$app" cat no_backup/us-sec-financials.json > us-sec-financials.json
# JSON Java 20240303 の jar を任意の絶対パスで指定
workdir=$(mktemp -d)
cp "$JSON_JAVA_JAR" "$workdir/json.jar"
bash android-private/tools/compile_us_replay.sh "$workdir"
java -cp "$workdir/classes:$workdir/json.jar" jp.valuehunter.privatewatch.UsRetryReplay \
  --coverage us-daily-closes.json us-sec-financials.json > us-assessment.json
```

日本は当日の公式JPX PDFと同日基準の内国普通株一覧が必要。JPX公表の一覧から抽出し、新規上場・上場廃止を適用した集合を使う。抽出の起点は `android-private/tools/jpx_daily_probe.py` の `ordinary_stocks`。一覧ファイルの先頭行はISO取引日、後続は一行一銘柄コード。デバッグアプリとテストAPKを入れた同じ端末に渡す。端末の自動財務・権利キャッシュに依存し、キャッシュが空でも母集団を縮めず結果を返す。入力を使用した際にPDFと一覧のSHA-256を出す。

```bash
app=jp.valuehunter.privatewatch.diagnostic19
day=2026-11-26
pdf="jpx-${day//-/}.pdf"
adb shell -T "run-as $app sh -c 'cat > $pdf'" < "$pdf"
adb shell -T "run-as $app sh -c 'cat > jpx-coverage-universe.txt'" < jpx-coverage-universe.txt
adb shell am instrument -w -e coverage_day "$day" \
  "$app.test/jp.valuehunter.privatewatch.JpxPdfGeometryProbe"
```

## 検証と残課題

ローカル JDK 17、Gradle 8.10.2、SDK 35。Android単体225件、デバッグAPKおよび計装テストAPKの組立、米国再生4件と関連Pythonテスト173件（米国145件、日本株28件）は成功。#159のGitHub通知ジョブは API 28/34/35 とも中止を確認した。統合ブランチのGitHub Actionsは未実行。API 35のローカルエミュレーターでは起動時の銅色エンブレム、ホームのヘッダーと下部4タブ、通信・無音通知の設定表示を目視確認した。無音通知計装テストは2回とも `Process crashed` で終了。初回は端末ログでアプリの起動ANRを確認し、無音・点灯・再起動後の履歴は未検証。

ローカルAPKは `jp.valuehunter.privatewatch.diagnostic19`、versionCode 30、`0.6.24-test-separate19`。SHA-256 は `85f1348091719f20aa28e1d1cd67cb260d936def0dc432709eeb63259bbba309`。ローカルデバッグ証明書のSHA-256は `b6d6892998eca85a1b33d3ebd2d0fa00605c8167071180c9e384776913dbedf5`。配布済みBuild30の署名と既存保存データの引継ぎは未照合。配布用APKは保留。

次の検証は日米の同日スナップショット取得と旧方式との同一入力比較、通知成功件数との照合、実機での無音・消灯からの点灯・再起動後の履歴。EPS不在時の独立した代替評価、財務以外の追加情報、JPX予算外の財務取得、再現可能な探索キュー、長期バックテストが残る。

## JPX財務取得0件の切り分け

2026年11月28日（日本時間）。PR #162で旧パーサーのまま取得を再計測したところ、累積592銘柄が保留となった。EPS・BPS照合保留554件、訂正版のiXBRLなし26件、通期開示を特定できず11件、通期iXBRLなし1件。実行時に新たに確認したのは16銘柄で、通信再試行は1銘柄。最初の192件単独の内訳は当時の実行に銘柄別成果物がなく、累積内訳と区別する。1301・6758・7203は取引所の企業開示検索がHTTP 200を返し、企業コードとiXBRLリンクを確認した。[旧版の銘柄別監査](https://github.com/osawamas/value-hunter-ai/actions/runs/46030414836)

Android API 35で同じ通期iXBRLを使い、旧版では解析できず、修正版でEPS 60・BPS 1,000を取得した。Androidで必須指定していたパーサー固有の機能設定を外し、DTD・ENTITYの事前拒否と外部参照の拒否を維持した。BPSが欠ける場合は、同じ企業の前年度資料から同じ連結区分・会計基準のEPSを確認する。株式の権利調整と公表日を既存処理で照合する。取得先、HTTP・解析結果、保存ファイルの記録、取引日の照合結果を成果物で銘柄単位に追跡できる。[修正版の再計測](https://github.com/osawamas/value-hunter-ai/actions/runs/46031309015)

3,689銘柄の分母は、月末マスターのプライム・スタンダード・グロース内国普通株3,686銘柄に、取引日までの公式上場・廃止を反映した集合。差分は正味3銘柄。4,958は引継ぎ書にある旧設定値で、当時のJPX銘柄一覧がないため、1,269銘柄の銘柄別差分は確定できない。同じ4,958という数値は別の米国株開発ログでは、2026-11-17の米国取引日に取得できた終値件数として使われている。JPX以外の区分やETFなども確認できるよう、公式マスターの区分内訳を出力する。

修正版の最初の実測では、旧版の成果物と192銘柄が一致した。192社の会社開示を解析し、178件のiXBRLを受信。192銘柄の保存を照合し、旧版でEPS・BPS照合保留だった178銘柄が取引日に使える財務を取得できた。11月26日の判定可能数は143/3,689（3.88%、厳格143、柔軟追加0）。基準の11件から132件増加し、割安36件、かなり割安0件、超割安0件。米国株は11月27日の5,080銘柄を確定したが、終値の取得・検証が完了せず判定率は未計測。[実測と銘柄別成果物](https://github.com/osawamas/value-hunter-ai/actions/runs/46031309015)

取得済み財務を再利用した2バッチの実測では384銘柄を新たに処理し、取引日に利用できる財務は累積533銘柄となった。判定可能は389/3,689（10.54%、厳格389、柔軟追加0）、割安97・かなり割安0・超割安0。公式マスターの全商品区分は4,444行。監視対象はプライム1,546・スタンダード1,550・グロース590の内国普通株コード3,686を基準に、取引日の上場・廃止を反映した。Hachiquantの再計測は初回にXLS読込依存関係が欠けていたため、その依存関係を追加した。[2バッチの実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46032217205)

## 11月28日（日本時間）の再開結果

PR #162の統合ブランチ `integration/valuehunter-flexible-coverage` で作業。日米の判定処理を変更したコミットは `117902bf` と `a5c30a63`。通知計装の最新修正は `3e5067e8`。UIとブランド資産のファイルには変更を加えていない。

| 対象取引日 | 監視対象 | 厳格 | 柔軟追加 | 合計・判定率 | 割安／かなり割安／超割安 |
|---|---:|---:|---:|---:|---:|
| JPX 2026-11-26 | 3,689 | 555 | 0 | 555（15.04%） | 145／0／0 |
| 米国 2026-11-27 | 5,080 | 未計測 | 未計測 | 未計測 | 未計測 |

JPXは終値3,655、有効財務794。従来の累積547件から8件増えた。新たな取得で企業開示16件、iXBRL受信14件を確認し、企業開示のHTTP 503で取得を停止してバックオフを保存した。前回、有効財務780件から厳格判定に入らなかった243件は、EPSまたはBPSがゼロ以下173件、株数基準確認中70件。今回の保留は177件と72件。取得枠を最大4バッチに拡張した計装は、保存済み進捗を再利用する。日本株の90%は未達。[銘柄別監査と判定実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46061801303)

Hachiquantで、月末マスター3,686件中3,623件の終値・円建て通期EPS/BPSが揃った。3市場から抽出した6社すべてで公表日を照合し、取引日前だった。JPX権利月報では2025年1月から2026年10月までを検証し、2026年11月分が欠けていたため、6社すべての株数基準を保留した。値の原本突合と本番採用も保留。JPX・Hachiquant・DoltHubへのCodexクラウドからの接続はプロキシのCONNECT段階で403。公開の標準GitHubランナーで取得を試行した。[Hachiquant利用条件](https://hachiquant.com/legal) · [市場取得監査](https://github.com/osawamas/value-hunter-ai/actions/runs/46061801303)

当期BPS欠損時、比較可能な2期のEPSと権利基準を確認した前期BPSを使い、保守的なPER/PBR条件を満たす場合に「かなり割安」まで判定する回帰テストを追加した。独立した価格履歴・同業比較、追加の非伝統的情報と探索キュー、十分な代替根拠によるJPX柔軟第3段階は残課題。

米国DoltHubの終値取得は、タイムアウトを同じ種類として扱い、小さいページへ切り替えて同じコミットの続きを取得する。11月27日取引分はHTTP 200で終値0件の回とタイムアウトした回を確認し、全市場の判定率は未計測。Android単体234件、米国の保存データ再現4件、デバッグ・計装APKの組立に成功。ブランド画面CIはAPI 28・35で成功。[市場再検証](https://github.com/osawamas/value-hunter-ai/actions/runs/46063404288) · [ブランド画面CI](https://github.com/osawamas/value-hunter-ai/actions/runs/46062488585)

通知CIではAPI 28・34・35で無音、画面点灯、履歴と再起動後の重複防止、Wi-Fi復帰を確認。後続の終値補完テストが、SEC財務と開示の同形URLをどちらも財務取得として数えて失敗したため、計数をcompanyfactsに限定した。実機の動作は未検証。[通知の検証](https://github.com/osawamas/value-hunter-ai/actions/runs/46062488708) · [修正後の通知CI](https://github.com/osawamas/value-hunter-ai/actions/runs/46064200091)

API 28・35は通知計装の全工程に成功。API 34の再起動後は補完した銘柄が優先候補に入り、通知権限が未許可だったことを診断ログで確認した。再起動完了時に計装用の通知権限を再付与するよう変更した。[API 34の診断](https://github.com/osawamas/value-hunter-ai/actions/runs/46064986867/job/140728022839)

## 11月28日（日本時間） 判定経路の拡張

PR #162の `a01fd026` から継続。日本基準の公式決算短信から営業CF・売上高・総資産・純資産・期末発行済普通株式数を抽出する。比較できる前期営業利益がある場合は改善傾向も検証する。PER/PBRを使えない場合に、正の営業CF・売上高と保守的な株数に基づく時価総額、純資産比率を組み合わせて評価する。強い営業CF、健全な資産構成、営業利益の改善で三段階まで到達する。債務超過や営業CF不足など、根拠のある割安対象外も判定結果として記録する。増資・自己株式処分等の開示がある場合や、直近の株数関連開示の確認が欠ける場合はこの経路を保留する。既存の部分EPS経路と厳格経路を維持した。[JPX iXBRL仕様](https://www.jpx.co.jp/equities/listing/disclosure/xbrl/nlsgeu000005vk0b-att/325-001-02_Summary_instance.pdf)

既存キャッシュのうち、日本基準でEPS・BPSに欠損または非正値のある銘柄を新しい財務項目の取得対象にした。日付を種にした探索は、未取得に加えて再照合対象にも適用し、急ぎの開示を保護する。探索順序を判定点に使わない。503・429のバックオフ時刻を保存し、定期取得はその時刻以降に再開する。

Hachiquantの抽出サンプルを金融庁EDINETの提出記録と原本CSVに照合する機能を追加した。公表日・証券コード・書類ID・会計期を一致させ、同じ報告範囲の原本EPS/BPSを比較する。CSV上で期末株数が一意かも記録する。EDINET APIキーは環境変数からのみ読み込む。原本の期末株数と売買日現在の株数基準は別に確認する。[金融庁 EDINET API資料](https://disclosure2dl.edinet-fsa.go.jp/guide/static/disclosure/WZEK0110.html)

米国の監査ではDoltHubの一括取得のほか、同一リビジョンで上場監視対象を100件ずつ照会する経路を追加した。別提供元として調べたMarketParquetの無料データは分割調整済み。ROICの全銘柄一括取得は有料条件がある。11月27日の保存済み公式上場ペアは5,080銘柄で、Codexから終値取得を試したが通信段階で終了した。推定値による補完はしていない。[MarketParquet 無料サンプル仕様](https://marketparquet.com/guides/free-historical-stock-data) · [ROIC一括取得仕様](https://www.roic.ai/api/docs/bulk/stock-prices)

5年間の価格、業種内相対評価、開示原文からの受注・特許等の独立した加点、Hachiquantの全銘柄照合と本番利用は未完。UI、ブランド、通知の配信処理に変更はない。

## 2026-11-28 再開時点

[PR #162](https://github.com/osawamas/value-hunter-ai/pull/162) の統合ブランチを継続。[30dcf061 の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46113439673) は11月26日東証3,689銘柄中1,356（36.76%）、厳格1,202、柔軟追加154、三段階397・5・0。未判定の内訳は財務根拠不足2,155、株式異動未確認144、終値欠落34。Hachiquantと照合した年次原本は39件。新しい資料の確認は旧処理で38件が一律に曖昧扱いとなったため、EDINET側の該当書類なし・訂正・半期書類の競合を切り分ける。

[米国5,080銘柄のスコープを確認した実行](https://github.com/osawamas/value-hunter-ai/actions/runs/46061801303) ではDoltHubのHTTP応答は200、当日終値は0件。最新上場一覧は時刻検証を通らず、全銘柄の判定可能率は未計測。監査ではNasdaqの公式終値をAAPLについて別途照合する。これは一次市場の公式終値のため、全米統合終値として扱わない。再生の取得・タイムアウトの結果も別のJSONに出力する。

[04ecd19d の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46144366974) では、同じ11月26日の東証3,689銘柄中1,979（53.65%）を判定。厳格1,810、柔軟追加169、三段階570・5・0。公式財務の取得処理で768件を新たに確認し、利用可能な財務記録は2,344銘柄。未判定の内訳は財務根拠不足1,453、株式異動未確認223、終値欠落34。前回から623銘柄増加し、90%にはさらに1,342銘柄の有効な判定が必要。

EDINET原本の年次照合は40件中39件。39件とも後続の半期書類を特定したが、書類の取得・公表日・会計期の確認条件を満たせず、代替経路からの加算は0件。該当39件は同実行の jpx-later-filings.json に記録した。米国は5,080銘柄の保存済みスコープを取得できたが、再生が100秒でタイムアウトし未計測。Nasdaq公式APIはHTTP 200、AAPLの指定された2取引日の組は照合できなかった。Market HistoryはHTTP 403。FinzDataはキー未登録。Codexクラウド内からDoltHub・Nasdaqに接続した際の403は、配信元に到達する前のプロキシ応答。

Android単体236件、JPX照合・評価用Pythonテスト8件、FinzDataテスト2件、Java監査ツールのコンパイルとAPKのビルドを確認。[再起動を含む無音通知・再点灯防止・履歴](https://github.com/osawamas/value-hunter-ai/actions/runs/46144366962) と [ブランドUI](https://github.com/osawamas/value-hunter-ai/actions/runs/46144366960) のエミュレータCIも成功。保留中のSGXの別ワークフローは失敗。

### 米国終値をFinzDataの無料枠で検証する

1. [FinzData公式の登録画面](https://api.finzdata.com/)でアカウントを作成し、カード不要の無料プランでAPIキーを発行する。
2. [リポジトリのActionsシークレット設定](https://github.com/osawamas/value-hunter-ai/settings/secrets/actions)で **New repository secret** を選ぶ。名前に `FINZDATA_API_KEY`、値に発行したAPIキーを入力し **Add secret** を押す。
3. 次の **Build30 public market coverage** の実行結果から `us-finzdata-close-probe.json` を確認する。監査はアカウントのプランが無料であることを確認し、日付指定のAAPL終値を1銘柄試す。

[FinzDataの公式料金表](https://finzdata.com/pricing)では、無料枠の日足は直近12か月、1日1,000リクエスト。毎日5,080銘柄を1銘柄1リクエストで更新する用途には枠が足りない。公式のサーバー側バッチジョブと一括ファイルは有料プランの機能。無料枠で利用できる全銘柄一括経路は確認できていない。

### 78fa463c の実測と半期報告書の修正

[市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46147453161) では11月26日の東証3,689銘柄中2,114（57.31%）。厳格1,944、柔軟追加170、三段階617・5・0。未判定1,575件は財務根拠不足1,308、株式異動未確認233、終値欠落34。終値欠落コードは成果物の jpx-finance-audit.json に記録した。保存済みの米国上場一覧は5,080銘柄を確認できたが、DoltHubは銘柄別取得段階でソケットタイムアウトとなった。

半期原本を照合する前に39件が保留された。例として5994の一覧上の終了日は2027年3月31日で、2026年11月5日の提出日より後だった。半期の終了日は原本CSVの CurrentPeriodEndDateDEI で確認するよう修正した。書類の照合に成功しても、売買日の株数基準と財務値を確認するまで判定に加算しない。

### 0483aee5 の再検証と追加実装

[半期報告書の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46148258213) では、33件の原本で半期末日を確認。半期末の株数とBPSは33件とも未確認で、代替財務経路からの加算は0件。次の実行では未確認書類のタグ名とコンテキスト名を記録し、照合時間枠を125秒から155秒へ拡張。EDINETへのリクエスト間隔は従来どおり。

日本株では、営業CF・売上などを一式で取得できない銘柄向けに、確認済みの2期のBPSとEPSを使う経路を追加。会計基準、対象期間、株式異動を既存経路で照合し、純資産を保持しながら赤字が縮小している場合に帳簿価値と価格を比較する。候補の上限は第1段階。同じ2期でも純資産が大きく減った銘柄や損失が拡大した銘柄は保留する。

米国株では端末の既存DoltHub経路を維持。端末の MarketNetwork は通信停止・Wi-Fi設定を尊重し、クラウド監査では別のJava HTTPクライアントを使用する。クラウド監査ではDoltHubの固定リビジョンで完了した終値バッチを後続タイムアウト時にも保持する。取得済み銘柄だけで分母を縮小せず、5,080銘柄を分母にする。

米国終値の追加候補として、[Alpaca Basicの過去データ](https://docs.alpaca.markets/us/docs/about-market-data-api) に対して、[複数銘柄の日足API](https://docs.alpaca.markets/us/reference/stockbars) でAAPLとIBMの遅延SIP日足を一度に照合する監査を追加。個人用Paper TradingのAPIキーを使う場合は、GitHub Actionsのリポジトリシークレットに ALPACA_PAPER_KEY_ID と ALPACA_PAPER_SECRET_KEY を登録する。検証は注文を送らず、出力には照合件数だけを含める。無料枠での実応答と全銘柄のカバー率は未確認。

[52533bda の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46150190744) では、日本株の判定可能率は57.31%（2,114／3,689、厳格1,944、柔軟170、三段階617・5・0）。今回追加した2期の帳簿価値を使う経路による市場全体の純増は確認できなかった。EDINETの39件すべてで半期末日を確認したが、株数とBPSは未照合で、Hachiquantからの加算は0件。米国の保存済み一覧は5,080銘柄。DoltHubの再生はソケットタイムアウトで、判定可能率は未計測。Alpacaのキーは未登録。

### Alpacaキー登録後の米国監査

保存済みの同日上場一覧をJavaで検証し、AlpacaでAAPLとIBMの遅延SIPを先に照合する。両銘柄が照合できた場合、同じ取引日の分割未調整終値を100銘柄ずつ取得し、既存の米国判定エンジンに渡す。銘柄・日付・重複を検査し、判定の分母には元の上場一覧を使う。取得単価の元データとキーは公開成果物に含めず、提供元と取得件数だけを記録する。終値が得られなければ既存のDoltHub経路を使う。財務・分割・為替の独立照合は従来どおり必要。

5年分の分割調整済み日足はAAPLとIBMで取得可能性を確認し、期間と件数を記録する。5年の履歴を使った相対評価・バックテストへの接続は未実装。

[530cb30f の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46152816773) で、Alpacaの遅延SIP終値は2026年11月27日の5,080銘柄をすべて照会し、5,075銘柄（99.90%）を確認。AAPL・IBMの5年の日足は2021年11月29日から2026年11月27日の各1,255取引日。米国株の判定可能率は SEC_USER_AGENT が未設定のため未計測。次の実測には、GitHub Actionsの同名シークレットへ連絡可能な氏名または組織名とメールアドレスを含むUser-Agentを登録する必要がある。

同実行の日本株は11月26日終値で2,886／3,689（78.23%）、厳格2,705・柔軟追加181、三段階876・5・0。未判定は財務根拠不足441、株式異動未確認328、終値欠落34。90%までは435銘柄。EDINETの半期原本では株数合計が InterimInstant の NumberOfSharesIssuedSharesVotingRights に現れることを確認し、半期末の発行済株式数として読む処理を追加。BPSと評価日の株数基準の照合が必要なため、Hachiquantからの加算は0件。

[ecfca253 の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46154197745) は日本株2,886／3,689（78.23%）。EDINETで半期末の株数を39件照合し、20件は年次原本と値が異なり、19件は一致。BPSと評価日の株数基準を確認できていないためHachiquantの加算は引き続き0件。米国はAlpacaの5,075／5,080終値を再確認。欠落銘柄はEFTY・OST・PC・SVA・UCFI。DoltHubの欠落照会と分割照会はいずれもタイムアウト。Alpacaの企業行動APIを使う経路を追加し、SEC財務照合に進めるか再検証する。

5年履歴の試験ではAAPLとIBMの共通1,255取引日を用い、252日騰落率と200日移動平均を使う50窓中45窓が条件を満たした。20取引日後の価格上昇27窓、もう一方を上回った窓27。対象2銘柄の価格ベースの試験で、配当・費用込みの戦略収益や全銘柄での成績は未検証。実運用の評価点や通知には加えていない。

[090b915d の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46157489607) で、米国株の初回全対象判定を完了。2026年11月27日の5,080銘柄中1,686銘柄（33.19%）を評価し、厳格1,352、柔軟追加334。三段階は合計39・26・6（厳格14・13・0、柔軟25・13・6）。SEC照合対象4,669銘柄を処理し、財務行は2,941銘柄。未判定の主因はSECの読み取り・検証に通らなかった1,288件、非正の財務1,022件、財務または発行体照合の欠落406件。終値欠落5件に対するDoltHubの補完結果は0件。日本株は2,886／3,689（78.23%）で、厳格2,705、柔軟追加181、三段階876・5・0。

[ca30418c の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46158926311) は米国1,703／5,080（33.52%、厳格1,352、柔軟351、三段階41・26・6）。新しい営業CF・年次EPS・純資産の経路で17銘柄が判定可能となり、割安該当は2件増。日本株は2,886／3,689（78.23%）。保留されたSECアーカイブ1,288件は、すべてファイル名のCIKとJSON内のCIKの照合が通らなかった。発行体の単独APIへ最大20件を再照会し、応答のCIKまで一致した場合だけ採用する回復経路を追加。再照会の効果は未計測。

超割安6件はDAC、DSWL、ESEA、GASS、RYN、VITL。財務公表日、SEC提出書類番号、年次EPS3期、根拠4項目、算出スコア、予算内株数を成果物の ultra_value_audit に出力。個別の端末通知は未実施。

[6dbcc56a の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46160894425) で米国株は1,933／5,080（38.05%）、厳格1,482、柔軟追加451、三段階59・39・8（厳格22・15・0、柔軟37・24・8）。4,669銘柄を処理。SECアーカイブのCIK不一致は1,288件から7件へ減少し、残り7件は個別API照会でも回復0件。監査用JSONライブラリの整数変換が先頭ゼロ付き文字列を拒否することを再現し、既存の10桁以内の十進CIK照合に統一した。判定可能数の純増は230銘柄。日本株は2,886／3,689（78.23%）。

旧方式の98点はPER100×50%、利益の安定性90×20%、営業CF100×20%、財務健全性100×10%の合計。新方式は米国柔軟判定の最上位候補にPER区分内の差と公表後日数を反映し、従来6銘柄はDAC90、DSWL95、ESEA94、GASS93、RYN89、VITL90点。これらは割安評価点であり、上昇確率ではない。新たな超割安該当はHG86とODD87。業種リスク・景気循環は未反映。

[035affcc の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46163276888) は米国1,933／5,080（38.05%）、厳格1,482・柔軟451、三段階59・39・8。残るCIK 7件は個別APIの応答でも一致せず、回復0件。再照会上限は1回20発行体、同一発行体は1回、350ミリ秒の間隔を維持。日本株は2,886／3,689（78.23%）。EDINETは別の40銘柄を試行し39件の年次原本を照合したが、判定への加算は0件。

5年履歴の検証は8銘柄とRussell 3000連動ETFのIWV、共通1,255取引日を使用。シグナル判定後の次の取引日終値から20取引日を比較し、50窓中43窓で条件を満たした。24窓で価格上昇、21窓でIWVを上回った。現存銘柄から選んだサンプルの価格ベースの検証で、指数そのものの成績、配当、取引費用、全監視銘柄での効果は未検証。

[ba9eb841 の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46164689434) は米国1,985／5,080（39.07%、厳格1,482、柔軟503、三段階72・42・8）。同一の年次原本で2期の営業CF・売上を検証し、直近利益が非正でも財務健全性と時価総額との比較が可能な52銘柄を追加。新経路の割安該当は13、かなり割安3、超割安0。従来の帳簿価値による回復は18銘柄で重複計上はない。未判定3,095の上位は非正財務1,192、親会社純資産の欠落412、財務または発行体未照合406、評価根拠不足308、提出書類と株数の未照合281。

日本株は2,886／3,689（78.23%）。EDINET年次原本40件のEPS・BPS・期末株数を照合。後続書類を確認した39件は、株数一致・BPS未確認23、株数差異・BPS未確認15、株数一致・BPS差異1。残る1件は年次または訂正書類の確認待ち。株数とBPSの両方が同じで、公式権利情報が連続して確認できる場合の評価入力経路を追加したが、今回の実データでは該当0件。

[ce10c224 の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46166466322) は米国1,985／5,080（39.07%、厳格1,482、柔軟503、三段階72・42・8）。親会社純資産を欠く銘柄に対し、同じ年次報告書の資産・負債、2期の営業CF・売上、表紙の発行済普通株式数を使う独立経路を実装。米国会計基準を対象とした初回の通過は0件。外国企業のIFRS年次報告書も別系統で扱うよう拡張し、回帰テストを追加した。

日本株は2,886／3,689（78.23%、厳格2,705・柔軟181）。半期原本の同じ期末・連結区分で、普通株式に係る純資産とBPS算定用の普通株式数が明記された場合だけBPSを算出。発行済み株数の総数を算定用株数に置き換えない。年次原本36件を照合したが、確認できた後続書類35件に算出条件を満たす事実は揃わず、Hachiquantからの加算は0件。

[0bef4906 の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46167564219) は米国1,990／5,080（39.17%）、厳格1,482、柔軟508、三段階72・43・8。IFRS等へ拡張した親会社純資産欠落時の営業評価で5銘柄を判定し、かなり割安1銘柄を追加。従来の営業CF・売上による非正利益の回復は52銘柄。日本株は2,886／3,689（78.23%）、厳格2,705、柔軟181、三段階876・5・0。別の年次原本40件を照合した。後続半期39件のBPSは算定に必要な根拠を確認できず、Hachiquant経由の追加は0件。

[e58dd3e2 の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46170727967) で5年履歴の経路を既存Android判定へ接続。日本株は60か月の調整済み月次終値、直近の株式異動照合、反発、正のEPSを併用。米国株は評価日の終値が一致した5年履歴、直近の反発とIWVに対する相対推移、正のEPSを併用。新経路はいずれも第1段階まで。端末では日本側の jpxHistoryFile と米国側の usHistoryFile の監査済み任意アセットを利用する。米国の試験は8銘柄で5年幅を確認したが新規判定0件。日本の市場実行には監査済み5年履歴を投入していないため新規判定は0件。市場全体は米国1,990／5,080（39.17%、厳格1,482・柔軟508、三段階72・43・8）、日本2,886／3,689（78.23%、厳格2,705・柔軟181、三段階876・5・0）。同業比較、開示原文や無作為探索の拡充は未完。

[13b3e594 の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46172494142) は米国1,991／5,080（39.19%、厳格1,482、柔軟509、三段階72・44・8）。Alpacaで全5,080銘柄を835回のリクエストで照会し、全5,080銘柄で履歴あり、同日終値5,075、5年幅3,810銘柄、価格条件を満たした履歴326銘柄。営業CF・売上と履歴を組み合わせた経路が1銘柄を追加し、かなり割安に該当。EPSと履歴による追加は0。SQLiteの途中保存・差分更新はローカルで継続できる。公開ランナーでは元データは実行内だけに保存し、公開成果物は件数のみ。

日本株は2,886／3,689（78.23%、厳格2,705・柔軟181、三段階876・5・0）。JPX月次履歴の取得工程は有効なAndroid入力を得られず、履歴による判定追加は0件。PDF抽出依存関係の確保と、次回の月別失敗理由を出力する処理を追加した。

[15a06baf の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46175625121) で、JPXの月次相場表と権利資料は60か月分を取得・解析。公式月末一覧3,686銘柄のうち3,254銘柄が分割調整済み60か月を満たした。判定は東証3,689銘柄中2,887（78.26%）、厳格2,705、柔軟182、三段階877・5・0。同業比較で1銘柄を追加した。月次履歴のみを併用した経路およびEDINET・Hachiquantからの追加は0。

米国は1,991／5,080（39.19%、厳格1,482、柔軟509、三段階72・44・8）。1・2・3・5年の取引日充足条件とIWVとの比較を導入し、価格条件は372銘柄で成立（1年15、2年11、3年20、5年326）。追加46銘柄の履歴シグナルから判定可能数の純増はなかった。旧条件326銘柄の内訳は、履歴なしで判定済み121、履歴で追加1、非正財務101、評価根拠不足25、財務または発行体未照合23、親会社純資産欠落22、その他33。分類の全項目は us-archived-coverage.json に記録した。

[27d8f981 の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46226925806) は日本株2,887／3,689（78.26%、厳格2,705、柔軟182、三段階877・5・0）。PSRと営業CF利回りを用いたPER非依存の同業比較を実装し、根拠のある非割安を独立集計。新経路の判定追加・非割安追加は各0件。営業財務と終値がある未判定199銘柄のうち198銘柄が株式異動確認待ち、1銘柄が通期資料のiXBRLなし。通常の取得枠に探索枠を移し、今回の更新処理は24件を確認したが、探索による純増は個別に未計測。EDINET・Hachiquant経由は追加0件。

米国株は1,991／5,080（39.19%、厳格1,482、柔軟509、三段階72・44・8）。5年幅は米国3,810、日本3,254で計7,064銘柄。営業CF・売上と履歴を併用した米国の既存追加は1銘柄で横ばい。

### 株式異動の確認待ち198銘柄の再照合

[220639ec の市場実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46229634123) では、日本株は2026年11月26日の2,887／3,689（78.26%、厳格2,705、柔軟182、三段階877・5・0）。前回の対象198銘柄を銘柄コードで突き合わせると全件が保留で、うち再取得ログがあったのは1銘柄。株数を使わない新経路の判定とEDINET・Hachiquant経由の追加は各0件。米国株は保存済みの2026年11月27日一覧による再生で1,991／5,080（39.19%、厳格1,482、柔軟509、三段階72・44・8）。別途取得した上場一覧は同日性を確認できなかった。

公式JPX権利落月報60か月から得た分割・併合比率をAPKに取り込み、発行企業の開示原本の基準日と照合する。照合結果が衝突した場合は保留。株数を使わない経路には、調整済み株価履歴を終値までつなぐTDnet日次一覧、営業CF・営業利益の2期比較、資産に対する純資産を使用する。再取得の優先対象を対応する分割比率が既にある銘柄だけから、株式異動保留で営業財務がある銘柄へ拡大した。再照合は既存の通信制限と途中保存を使う。無作為探索は照会、新規情報の確認、照会後に判定可能となった件数を個別に計測する。優先順の修正後と探索の実銘柄集計は次回の市場実行で確認する。

[通知回帰](https://github.com/osawamas/value-hunter-ai/actions/runs/46229634169) はAPI 28・34・35で成功。API 34はエミュレーターがテストプロセスに接続できず、当該ジョブの再実行で成功。[ブランドUI](https://github.com/osawamas/value-hunter-ai/actions/runs/46229634125) はAPI 28・35で成功。

### 米国株のPER非依存評価と探索枠

SEC submissionsのCIKと業種コードを照合し、同一SICの別の発行体が5社以上ある場合に売上倍率・営業CF利回りとその業種中央値を比較する。株式異動未照合、親会社純資産が非正、金融・公益の対象はこの比較の範囲外。売上・営業CFの前年比と営業利益の悪化を反映し、同じ評価日の終値に一致する1年の株価推移を同業の推移と比較する。同業に対して売上倍率が高く営業CF利回りも低い場合は、割安非該当として記録する。同業数不足時は株価履歴・営業CF利回り・売上倍率・財務健全性を併用する。足りない株価履歴の重みは利用できた評価軸へ再配分し、根拠数と評価点は別々に保存する。追加判定と既評価銘柄の段階昇格は個別集計する。

SECの8-K原文を予算内で取得し、契約締結という事実が確認できた場合だけ既存の根拠に補足する。会社提出のXBRLで確認した自社株買い支出も補足に利用する。契約の採算、特許、新規事業の将来価値は推定しない。日本株の無作為探索は通常の取得順の4番目を予約し、既存の総通信枠内で証拠取得と判定追加を計測する。

[bec2b661 の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46236578819) では日本株2,887／3,689（78.26%、厳格2,705、柔軟182、三段階877・5・0）。探索専用枠は照会1、新規根拠0、追加判定0。米国株は保存済み同日一覧の1,990／5,080（39.17%、厳格1,482、柔軟508、三段階72・43・8）。SECの提出情報ZIPは開けたが評価行へ取り込んだSICは0件で、同業比較、同業不足時の代替、開示原文からの追加は0件。ZIP内の発行体ファイルの索引を追加し、先頭ゼロを含むCIKを既存の十進数照合に統一した。次回の監査では見つかった索引数、CIK不一致、SIC欠落、解析失敗を分類する。

### 独立根拠の統合と条件別比較

米国の従来判定を通らなかった銘柄に、売上倍率と営業CF利回りをまとめた評価軸、財務健全性、営業推移、株価履歴を組み合わせる経路を追加した。数値の使い回しを避けるため、同じ時価総額を分母とする二指標を一つの根拠群として扱う。営業推移は低い重みとし、独立した財務健全性または株価履歴で補強する。株数基準が確認できている場合、直近の親会社純資産と時価総額の乖離、複数期の営業CFの継続、株価の回復を使う経路も追加した。確認済みの財務悪化は減点または保留に反映する。日付と照合の矛盾は保留する。

同じ市場入力で、裏づけ数、貸借情報欠損時に許容する株価履歴、営業CF利回り、売上倍率の必須条件を一つずつ変え、追加件数と低信頼件数を記録する。比較条件は実運用・通知へ反映しない。日本株の探索枠は総リクエスト数を増やさず通常バッチ内で3枠に拡大した。収益率と誤判定率の比較には別日付の事前時点スナップショットと後続価格が必要であり、単一セッションの横断比較からは算出しない。

### 財務を必須としない市場評価

日米に共通する市場評価は、1年の価格位置・高値からの下落幅・直近安値からの回復と同業の年次価格推移を比較する。米国では同じ取引日に照合した出来高も利用する。市場情報だけで得た探索候補は割安度の集計や通知に入れず、日付を固定した無作為抽出で最大64銘柄を記録する。原文で確認した業務契約や日本株の自己株取得実績を別種の裏づけにする。日本株の特許、設備投資、新規事業、経営改善は開示タイトルを分類し、探索用の監査に記録する。正式な判定は市場データと企業活動の両方が確認でき、既知の悪材料がない場合に限る。判定できる割安度は相対評価の第1段階までとする。

同一銘柄の過去データで回復シグナルとその他を比較する。米国は21取引日後のIWV超過率を使用し、出来高の有無を揃えた上で出来高条件を加えた方式も比較する。日本は1か月後の価格上昇率を集計する。どちらも現在の監視銘柄を遡る市場シグナルの検証で、当時の開示を統合した投資成績ではない。

### 探索と正式判定の間の企業活動評価

企業活動を銘柄・開示ID・公表日・分類で照合する。同一開示、同日の一連の文書、同種の再掲は独立した根拠に数えない。古い開示は重みを落とし、原文で確認した契約または自己株取得実績を強い根拠として扱う。公開された弱い根拠は異なる日付と活動分類の組み合わせを要求する。日本の開示は受注、特許、設備投資、新規事業、事業提携、経営改善、自己株取得を分類する。米国ではSEC原文から特許、商業生産開始・買収完了、事業提携、自社株買い、経営改善に関する記載も照合する。重要な取消・中止は新経路の保留理由とする。

市場側には同業中央値、直近高値との距離、年内の最大ドローダウン、反発と確認できた出来高を組み合わせる方式を追加した。開示収集は前回の回復シグナルに該当する候補を優先し、同順位は取引日を固定した抽選とする。米国の原文取得は市場実行あたり24件まで。日米の成果物に銘柄ごとの保留理由を保存する。過去比較は市場指標の検証で、活動の将来利益や事業価値の推定には使わない。

[d8c4fad3 の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46266204698) では、米国の新規正式判定0件、判定可能2,023／5,080（39.82%）、探索35件。SEC原文24件の本文から、規則を満たす活動は0件。日本の新規正式判定0件、判定可能2,887／3,689（78.26%）、探索20件。日本の通信付き探索は3件、新規根拠0件。過去の下落耐性方式は米国の21取引日後IWV超過率42.07%（従来回復方式43.19%）、日本の翌月上昇率51.09%（従来方式48.77%、非回復群51.81%）。これらは現行上場銘柄の価格を遡った比較で、企業活動を含む成績の比較ではない。

前回48候補の今回の銘柄別照合結果を以下に記録する。複数条件に該当する場合は、悪材料、同業不足、活動根拠の順で主因を表示する。米国の原文を確認した前回候補は RIBB、EXFY、RDAC、MCHX、TECX、YHGJ、MYPS、JBIO、PMVP の9銘柄。各銘柄とも本文から対象活動を確認できなかった。

| 市場 | 主因 | 銘柄 |
|---|---|---|
| 米国 | 悪材料の開示 | RIBB、RDAC、INEO |
| 米国 | 同業不足 | TECK、VAL、AFYA、TDF、NIE、TRSG、OMSE、WIT、NU、CHNR、CII、BTBD、RDIB、YHGJ、USA、LBTYB、APLM、TGS、AEM、ACV、BMHL、AIO |
| 米国 | 活動の根拠なし | EXFY、SNTG、MCHX、GHRS、ZKIN、VERA、GIGM、UTSI、TECX、ARKR、MYPS、JBIO、PMVP |
| 日本 | 活動の根拠なし | 1871、4583、7500、5341、3823、4506、4151、6228、4438 |
| 日本 | 独立した活動根拠が不足 | 8801 |

### 並列の根拠を用いる評価

従来経路が判定できなかった銘柄に加重型を適用し、合意型と組合せ型は同じ対象に対して比較する。財務、価格履歴、企業活動は別の出所とする。価格履歴、景気耐性、同業相対値は同じ価格系列に影響されるため価格群を重複加算しない。企業活動は一次資料を確認した場合に信頼度を上げ、募集・契約の内容や規模が不明なら個別の利益予測には使わない。利用可能な根拠で重みを再配分する。価格評価を支える根拠がなく、独立根拠も不足する場合は探索候補のままにする。既知の悪材料や明確に反対方向を示す根拠は保留する。

各モデルの三段階、非該当、矛盾、探索を同じ実測入力から記録し、判定した銘柄は点数・信頼度・根拠数も記録する。一つの統合スコアを確率として扱わない。後続価格と過去時点の根拠を揃えた収益バックテストおよび正解ラベルによる誤判定率は未計測。

### 複合判定と方式別の比較

[0803fc35 の実測](https://github.com/osawamas/value-hunter-ai/actions/runs/46284584830) の銘柄別結果を比較。米国は3方式共通131銘柄、加重型と合意型のみ3銘柄、加重型のみ39銘柄。日本は順に21、14、6銘柄。合意型や組合せ型だけが判定した銘柄はなかった。割安該当だけの重複は米国14・3・39銘柄、日本2・14・6銘柄。

三方式を維持し、根拠の質を二乗で重みに反映する比較型と、同一銘柄で各方式が支持する場合や十分な質の価格根拠がある場合を調べる複合型を追加。モデルの票を新しい根拠には数えない。欠損した項目への点数は与えず、矛盾・悪材料は保留。探索では同じ銘柄を異なる根拠の組み合わせでも再計算する。根拠の一部を外した比較試験は通知へ反映しない。米国では契約原文に明記された米ドルの固定額を、株数と終値が照合できる場合だけ時価総額と比較する。契約額の比率は利益や割安点に換算しない。


## 2026-11-30 ChatGPT temporary takeover / Codex resume

Codex quota reported reset 2026-12-04 13:31 JST. Continue PR #162 on `integration/valuehunter-flexible-coverage`; fetch latest remote HEAD before changes. Do not merge main or run concurrent edits from the old PR branches. Baseline `2efb3c91c2a523257c0a08f9105978b32945eea9`: JPX 2928/3689 (79.37%, tiers 898/6/0), US 2196/5080 (43.23%, tiers 141/55/8), measured on Nov 26/27 respectively. These are prior reported measurements, not a fresh replay.

- `87486451`: existing Android SEC activity discovery now includes foreign issuer 6-K filings without domestic 8-K item codes. Existing issuer/date/URL validation, original-document parsing, request budget and scoring retained. This expands filing coverage, not a separate independent data provider.
- `5f26b425`: regression test for 6-K discovery, wrong issuer and out-of-window records. CI and actual incremental coverage not yet verified at this checkpoint.
- Next: prioritize independently sourced evidence, e.g. SEC Form 4 open-market insider purchases (exclude grants/options/automatic transactions; confirm issuer and transaction date), USAspending recipient identity and actual award obligations, and official Japanese issuer disclosures. Verify free access, source identity, timestamps, terms and actual market replay before using them. Avoid equating patents, awards or insider purchases alone with undervaluation. Do not treat multiple sources describing the same event as independent. Keep exploration separate from notifications and measured coverage.
- Preserve all approved UI/brand resources, app ID, Android 9/15 support, silent notification, wake, history, deduplication. No paid services, paid runners, exposed API keys or private contact details. Existing secrets remain in Actions. Compare same-date baseline, actual net added assessed symbols and tiers; do not report fixtures as market results. Verify CI and real-device limitations; no main merge until ready.
- Each development turn must append a dated checkpoint with actual commits, test evidence, measured counts, blockers and next task. On/after Dec 4 resume in Codex from latest PR #162 HEAD, read this file and do not reset to older SHA. Stop simultaneous edits before switching agents.


### 2026-11-30 SEC ownership disclosure integration

Commits cb8ce38c, 85cc3640, aa82ff47: add dated SEC Form 4 direct officer/director paid ordinary-share acquisitions as bounded issuer-activity evidence. Code P includes private purchases; do not label them open-market purchases. Excludes grants, derivatives, indirect ownership, equity swaps, flagged 10b5-1 transactions, footnoted transactions, wrong issuer, future dates, unsafe XML. Amount is reported purchase consideration, not USD unless separately verified. Activity alone never establishes undervaluation. Device uses existing disclosure request budget. Unit fixtures cover accepted/rejected paths. CI for aa82ff47: Android unit, APK, brand UI, US probe and public market coverage success; API34 notification instrumentation failed to attach after silent wake, reboot history and Wi-Fi recovery had passed. SGX dashboard refresh failed (SGX remains deferred; cause not investigated).

Commit c6a2f20a: connect Form 4 to UsLiveCoverage.java cloud audit. Existing submissions archive identifies latest ownership document; XML is routed through the same parser as Android. Existing cap of 24 document requests remains unchanged. Retried failed notification job run 46291805239; outcome not yet checked. New market replay and per-source added counts pending; do not claim coverage increase until measured. Prior market baseline unchanged for reporting purposes (JPX 2928/3689, US 2196/5080). Next: check CI, verify real Form 4 archive URLs and Android XML parser compatibility, check how many original purchases actually confirm and how many additional symbols become assessed; investigate SEC quarterly bulk insider data and independent government award evidence. Maintain existing UI, free-only operation and PR162; no main merge. On Dec 4 resume from latest remote HEAD, not this commit.

### 2026-11-30 US partial earnings fusion

8b9770cc, 1a8cdf11, 9a3d210f: use directly reported positive annual EPS as one financial price anchor for partial rows, without requiring BPS, revenue or operating cash-flow pair. Existing share-basis guard remains; annual period within 13 months, filed before valuation day; no independent evidence manufactured from same financial statement. Combine with existing price/activity origins; adverse/conflict guard retained. Unit fixture checks independent support and adverse rejection. New tier/coverage gain and CI not verified. At d1de14c9, APK, unit, brand UI and US probe CI passed; notification CI failed, market run 46294381900 was in progress. Inspect latest CI and actual replay before claiming improvement. Prior reported baseline JPX 2928/3689, US 2196/5080. Next prioritize source-specific evidence coverage (bulk SEC ownership and government awards), audit how many partial EPS rows now reach fusion, and avoid repeated single-condition tweaks. No main merge, UI changes or added paid provider. Codex resume latest PR162 HEAD and this checkpoint.

### 2026-11-30 user-approved price-first pivot

User explicitly approved switching development priority: scan abnormal price declines across all listed JPX/US symbols first, use available company/financial evidence second, do not discard partially available information. Keep existing three-tier valuation and notifications, add separately labeled exploration alerts for price-only anomalies, never count them as verified undervaluation. Target >=90% each for exploration monitoring and separately report genuine formal assessment. Preserve existing successful routes. No SGX expansion, no paid providers, no UI regression. Initial development priorities: 40% price monitoring, 25% integration of existing evidence, 15% new sources, 10% bounded evolutionary discovery, 10% validation (planning guidance, not fixed scoring). Four compact shared modules: contradiction, corporate transformation, contrarian, evolutionary/random exploration. Evolution initial scope random bounded combinations and out-of-time comparison (Lv3), no automatic live adoption; no need for separate large engines or paid AI.

- f8368a4a: fix three legacy Android unit regressions (missing date JSON fields in partial EPS fusion). Prior run 46296084088 had 269 tests, 3 failures; APK and US probe also failed; notification and UI passed. New CI pending.
- 829725b9: US Alpaca split-adjusted history now emits price_shocks with 1/5-session declines; minimum six consecutive benchmark sessions, exact assessment date, positive finite prices. Initial thresholds -8%/1 session or -15%/5 sessions, provisional and not valuation. Reports assessable and candidate counts independently, uses existing request budget. Regression test added in following commit. No device integration or JPX daily equivalent yet, no new alert delivered, no coverage gain measured. Benchmark calendar is a proxy; validate missing market days, corporate actions and same-date close consistency before live use.
- Next: confirm CI, extract actual US shock coverage and baseline vs formal counts, add short-history/volatility-relative shock metrics and same-date close/identity checks, integrate candidate prioritization and separate silent exploration history with deduplication, JPX daily adjusted history (monthly history cannot establish daily shocks), test on API28/34/35. Backtest with historical as-of inputs, benchmark-relative return and loss risk, separate training/testing periods, avoid survivorship claims. Keep current verified tiers intact. Latest prior formal baseline JPX 2928/3689; US 2196/5080; not fresh result. On Dec 4 Codex read latest HEAD and this checkpoint, not old SHA.

### 2026-11-30 price-first priority integration

553903b1: verify US price_shocks by date, benchmark tag, current close, 6–21 sessions, valid returns and recomputed shock flag. Give validated shock priority 4 ahead of older annual-history candidates for existing bounded SEC original collection. Independently count shock-assessable, shock candidates, and already formally assessed; no price-only formal valuation or notifications. Added UsPriceShockTest for six-session path, stale date, mismatched close, contradictory flag and insufficient sessions. At prior HEAD 179ab1b0 US probe CI succeeded; APK/UI/unit/notification/market jobs not yet completed at check. New CI and actual incremental coverage pending. Next: ensure shock collection not blocked by financial fetch failures, add JPX daily path, separate exploration alerts with identity and deduplication, then bounded discovery/backtest. Latest remote PR162 HEAD is canonical for Codex resume; no UI changes or paid providers.

### 2026-11-30 decouple price-first discovery from companyfacts

b354ba16: cloud audit queues verified price shocks before companyfacts iteration using separately identity-checked submissions archive; preserves early candidates when companyfacts absent/malformed or loop terminates. Replaces duplicate queued rows when ordinary processing succeeds; reserves 45 seconds of existing deadline when shock documents queued, retains overall 24-original cap. Measure potential reduction in finance coverage from reserved time; no change to thresholds or valuation counts. c0af65b8: Android finance worker continues separately checked disclosure discovery after companyfacts 404 or invalid JSON for eligible market candidates, preserving stop/throttle on other HTTP errors and transport failures. Previous f367d51e Android unit, APK, brand UI, US probe CI passed; notification and market CI in progress at inspection; SGX dashboard failed (deferred). New CI and live outcome pending. Next verify market report includes price-first queue counts, shock assessability and actual additional formal assessments; audit checkpoint handling of market-only rows, then add volatility-relative detection, JPX daily source and separate exploration notification path. Latest PR162 HEAD is Codex resume point; no main merge, UI change or new paid service.

### 2026-11-30 volatility-relative price-first discovery

7233624d / cbdcc35e: add a relative one-session shock criterion using 21 consecutive adjusted closes, median absolute return over the preceding 19 changes (excluding event day), and decline >= max(4%, five times baseline). Existing 8% daily / 15% five-session fixed criteria retained for short histories. Java verifies numeric metadata and recomputes flags; no new data requests or automatic valuation promotion. Python/Java regression fixtures added. Thresholds provisional; backtest separately, especially illiquid stocks and dividend events. Previous eeeccf7c CI: Android unit/APK/UI/US probe passed; notification CI failed (cause not yet inspected), market run 46300656778 still in progress when checked. New CI and actual coverage pending. Next verify artifacts, report distinct fixed/relative-only candidates, implement JPX daily adjusted data and separate exploration notifications, then compact contradiction/transformation/contrarian and bounded rule discovery. No UI change, paid provider or main merge. Codex resumes latest PR162 HEAD.

### 2026-11-30 compact discovery classifiers

96f2fc78 / da06098d: PriceFirstDiscovery adds shadow categories PRICE_ONLY, CONTRADICTION (verified acute decline + quality>=75 cheap financial anchor), TRANSFORMATION (qualifying issuer activity with original document), BOTH, MIXED (expensive anchor), ADVERSE. These are research hypotheses, not formal valuation or proven business transformation; no alert promotion or score changes. Audit counts and per-symbol classification added to US assessment. Current integration uses existing fusion inputs (partial/alternative routes); strict rows and early-held rows may lack classification inputs and default to PRICE_ONLY, not proof of absence of adverse evidence. Extend to all rows and represent unknown risk before notification. Regression test added. Previous HEAD 23d81b76 CI passed Android unit, branded APK, UI, US probe, silent notifications; market run 46301783851 still in progress; SGX deferred. New CI and actual coverage not yet verified. Next: check live market output, verify classifier across strict and missing rows, add JPX daily adjusted history, contrarian relative-to-benchmark and bounded evolutionary backtest, then separate exploration notifications. Keep formal 90% target separate, no paid API or main merge. Codex resume latest PR162 HEAD.

### 2026-11-30 market-relative contrarian exploration

33195eb1 fixes actual US probe and public market CI compilation failures at a612a526: pure Java compile_us_replay.sh omitted PriceFirstDiscovery. Android unit/APK/UI/notification had passed. Prior market run 46301783851 was cancelled; source job statuses do not prove coverage. 5729be3a / 72486d56: reuse same-session IWV returns in shock rows; classify shock market context separately as STOCK_SPECIFIC (relative underperformance, not proven issuer cause), BROAD_DECLINE, MIXED or UNKNOWN. Thresholds provisional: daily stock <=-4% and lag >=4 percentage points or five-session <=-10% and lag >=8 points; broad decline benchmark <=-3% daily or <=-7% five-session without stock-specific threshold. Audit counts and regression tests added, no live score or notification promotion. New CI and actual coverage pending. Next verify replay compilation, benchmark metadata/fixtures, complete all-row evidence and JPX adjusted daily source, then bounded evolutionary search with out-of-time validation. No UI change, paid provider or main merge. Codex resume latest PR162 HEAD.

### 2026-11-30 bounded evolutionary discovery prototype

3fcf089f / d3ca730d: RuleSearch generates 100 reproducible candidate rules (fixed reference plus 99 seeded random threshold combinations), varying 1/5-session decline, benchmark lag and prior volatility. Integrates into existing Alpaca history audit with fixed 22-session global sampling grid, exact matching sessions, next-session entry and 21-session price return relative to IWV. Last 365 calendar days held out; training outcomes crossing cutoff excluded; select up to 3 by training mean excess with >=100 windows, report holdout loss/beat/excess and all-window baseline. No live adoption, no new network requests. Current-listed survivorship bias, split-adjusted price only, no execution costs, overlapping cross-sectional observations, sparse sampling, no independent final validation after repeated design changes; not proof of undervaluation or predictive edge. Added test and US probe workflow triggers/tests; prior 001b8246 Android unit/APK/UI/notification passed, US probe failed on Maven HTTP429 (not a compile error); increased bounded curl retry, not guaranteed recovery. Public market still running at check. New CI, runtime cost and actual rule results pending. Next confirm market artifacts and runtime; avoid repeated full market runs cancelling one another. JPX daily path and separate alert delivery remain pending. Codex resume latest PR162 HEAD, no main merge or paid services.

### 2026-11-30 JPX price-first daily audit

1dd21a4e: new jpx_price_first_probe.py reuses official JPX daily PDFs, prior available trading-day PDF within seven days, verified document dates and existing exact-date rights exclusion records. Only positive afternoon close pairs, ambiguous/missing closes excluded; 8% one-session decline is exploration only. No claim of adjusted series or actual alert. Unit fixture and public market workflow integration added. Rights catalog availability may prevent coverage; missing rights record fails closed. Prior HEAD 00378ebd CI passed US probe (including rule-search fixtures), Android unit, APK, UI and notification; public market 46304923706 still running at check, SGX deferred. No fresh market counts yet. Need verify actual JPX audit report, PDF calendar continuity and rights coverage; then extend to 5/21 sessions, separate exploration notification path, validate all-row evidence and rule-search outcomes. Frequent PR updates cancel long market runs; avoid repeated triggers where possible. No main merge or new paid service. Codex resume latest PR162 HEAD.

### 2026-11-30 completed market run and price-first acquisition recovery

Run 46306429690 at c79dad88 completed. JPX daily exploration verified 3547/3686 (96.23%) and 8 candidates on 2026-11-26, no event exclusions. Official formal scope differs: JPX 2887/3689 (78.26%), tiers 878/5/0, US archived 2007/5080 (39.51%), combined tiers 84/45/8. US price shock assessable=0 and market paths=0; do not interpret candidates=0 as no market shocks. Prior formal baselines 2928/2196 not reproduced; varying inputs and history loss require investigation. EDINET report key unconfigured in this run; do not expose secrets. Android unit/APK/UI/US probe passed; notification emulator failed to attach, not an established notification logic failure.
ce26b159 raises bounded history import cap from 1 to 4 MiB, plausible oversized history failure, not confirmed because report metadata absent from logs. 06177f6b adds independent short-first 45-day split-adjusted acquisition across universe (100-symbol batches, benchmark first, max 240 seconds or quarter total budget); merges valid short shocks with existing long-history observations; compact JSON; preserves existing formal evaluation and total network time budget. Added fixture and workflow logging/archived history cleanup. New CI and actual US coverage pending, benchmark/date/close validation unchanged. Next inspect history acquisition counts and byte size, verify short batch response format and memory on API28, compare formal coverage against baseline; extend JPX short history only when rights confirmed; separate exploration alerts remain unimplemented. Latest PR162 HEAD is Codex resume point. No main merge, no paid services, no UI change.

### 2026-11-30 JPX device price-first notification connection

3adf8dcb / e1e65cdb: reuse existing JPX rapid reference notification queue (silent, existing history/dedup/retry mechanism). Add 8% downward moves across all scope including financially registered/assessed symbols, merge by code with previous ±8% reference path for unregistered symbols; preserve prior upward alerts. Explicit exploration-not-confirmed-valuation text; exact rights interval still required. Existing first-day baseline/stale/date dedup preserved. Added regression fixture for assessed decline, excluded code and assessed rising code. Device uses existing Report.close (may use morning fallback, unlike strict Python audit); align on afternoon-only for new path after review. No new formal tiers or coverage claim. Earlier dd6d007b CI unit/APK/US probe passed; UI, notification and market run 46311292404 still running when checked. New CI pending; frequent commits can cancel live audit. Next inspect completed US short-history results, fix any regression, validate JPX real-device notification wake/history and actual rights feed availability, then US exploration queue and JPX multi-session. No main merge, paid API or UI redesign. Codex resume latest PR162 HEAD.

### 2026-11-30 remove acute-decline gate from broader discovery

User explicitly corrected direction: finding undervaluation is the goal, not acute declines. 2d7af15d / d71e04ad introduce independent shadow Opportunity routes FINANCIAL_VALUE, MARKET_VALUE, ISSUER_CHANGE, MULTIPLE_EVIDENCE, PRICE_SHOCK_ONLY, MIXED, ADVERSE, NONE. Integrate for US strict, partial/alternative and market-only rows after applicable existing guards; preserve formal fusion and original notifications. Count verified non-shock opportunities separately from unknown price histories. Missing/early-held/identity-unverified rows not yet fully represented. Market inputs use existing annual path evidence, not proof of intrinsic value; issuer activity alone is exploration. Added regression fixture. Prior HEAD 3ddabaa2 Android unit/APK/UI/notification/US probe all passed; public market 46311764685 still running at check; SGX deferred. New CI and live counts pending. Next broaden US research queue to balance non-shock and shock candidates under existing budgets, add longer-horizon stagnation/recovery/relative signals, JPX integration, non-shock rule-search trials with out-of-time validation. Do not prioritize acute decline alone, do not introduce unvalidated weights, count exploration as formal coverage, merge main or pay for data. Codex resumes latest PR162 HEAD.

### 2026-11-30 broad rule search

337535cf / ce7b8ea6: add 100 reproducible exploratory rules across stagnation, recovery, relative lag and steady strength, separate from existing 100 acute-shock rules. Use 252 exact matched past sessions, annual return, drawdown, 63-session rebound, recent return and IWV relative return; fixed sampling grid, next-session entry, 21-session outcome, training-only selection, last 365 days held out, minimum 100 training windows; report best by family and baseline. No requirement for acute shock (same existing complete short feature window required), no automatic adoption or formal valuation changes. Steady strength is a price pattern, not intrinsic cheapness. Tests added. Prior HEAD 31865c22 Android unit/APK/UI/notification/US probe and public-market workflow succeeded; actual market counts not yet retrieved for that run, SGX deferred. New CI and runtime costs pending. Existing limitations: survivor bias, no fees/liquidity, correlated windows, no independent final validation after repeated design. Next inspect run 46314337651 results, improve US disclosure queue balance and connect JPX broader discovery. Main unmerged; no extra paid service. Codex resumes latest PR162 HEAD.

### 2026-11-30 diversified disclosure research

3e933bca: US cloud replay original disclosure queue no longer exclusively prioritizes acute shocks. Three groups: acute decline, other existing market patterns, and no market trigger (including unavailable history). Seeded rotation across groups, one document per issuer per pass, existing total cap 24 and deadline/HTTP stop rules. Early local submissions scan capped at 32 examined and 8 queued per group, reused evidence when financial row is obtained; no duplicate early market-only row when replaced. Financially available issuers with no market trigger can now enter queue if verified recent documents exist. CI output exposes group attempts and history import metadata. No live notification changes, no formal valuation threshold changes, no extra paid service. Quotas are balanced by round-robin, not fixed guarantees; actual attempts depend on deadline, archive coverage and upstream errors. New CI and live result pending; previous 200-rule Python tests and Android build passed. Need test group scheduling including empty groups and short deadlines, check duplicate issuer/share class requests, inspect market counts and JPX parity. PR162 remains unmerged; Codex resumes latest head.

### 2026-11-30 research and source audit (regular ChatGPT)

Verified PR162 HEAD ac3fea15. Source research: SEC quarterly Financial Statement Data Sets (https://www.sec.gov/dera/data/financial-statement-data-sets.html) and detailed Financial Statement and Notes Data Sets (https://www.sec.gov/data-research/sec-markets-data/financial-statement-notes-data-sets) are candidate free alternate parsing routes; same underlying filings as Company Facts, not independent confirmation. Quarterly publication lag: supplement, not live replacement. Join accession/CIK, filing accepted time, period, units, consolidated context, dimensions, amendments; test missing vs existing facts, do not conflate parent equity and total equity. Use EDINET existing free route for Japan. J-Quants free data delayed and detailed BS/PL/CF restricted (https://jpx-jquants.com/ja/spec/data-spec); no paid upgrade. French data library (https://mba.tuck.dartmouth.edu/pages/faculty/Ken.french/data_library.html) provides aggregate factor/portfolio histories for hypothesis checks, not stock-level live valuation.

Code audit: us_alpaca_history.py broad rule research runs after short signal validity guard; decouple from short shock parser, preserve matched sessions/next entry. ParallelValuation.market labels price position near annual high as value=37 and anchor; price strength alone cannot establish overvaluation, test discovery-only treatment before formal changes. Strict US exploration branch adds book and market but no directly reported EPS anchor unlike partial branch; reuse dated validated EPS, avoid mismatched periods and splits. Existing earnings and book anchors apply fixed absolute thresholds across industries; test sector-specific percentiles and normalized earnings, cash-flow yield, FCF yield, EV/EBITDA (exclude banks/insurers), net cash, sales+margin; avoid counting correlated financial ratios as independent origins. Add explicit business improvement vs price lag feature using comparable periods as known on filing date, not merely cheap financial anchor plus price weakness. Existing shock/price-only rules do not prove intrinsic value. Keep discovery distinct from confirmed valuation and risk. Prior JPX actual 2928/3689 (79.37%), 393 more required for 90%; US fresh listing pair unverified. No new executable changes or measured uplift in this research turn. Next Codex tasks: source fixture from SEC quarterly archive and quantify marginal coverage, strict EPS audit, independent broad replay guard, point-in-time improvement feature with out-of-time validation, no automatic rule adoption. No main merge or paid service.

### 2026-11-30 SEC fallback and fundamental-price divergence research

SEC confirms Company Facts API covers non-custom taxonomy and facts applying to entire filing entity (https://www.sec.gov/search-filings/edgar-application-programming-interfaces). Quarterly face financials (2026 Q3 ZIP 62.13 MB) https://www.sec.gov/dera/data/financial-statement-data-sets.html and detailed notes https://www.sec.gov/data-research/sec-markets-data/financial-statement-notes-data-sets are free alternative extraction routes, not independent source confirmations. First measure on identical archived US universe/date: baseline 2196/5080=43.23%, remaining 2884, 2376 incremental needed to 90%. Earlier 3057 unassessed cohort reasons 1247 missing CF/sales,1160 nonpositive profit/equity,409 missing parent equity (overlap, not current exact cohort). No actual marginal rescue count measured. Join exact ticker/exchange/CIK, accession, accepted date, filing period, currency, consolidated context; validate custom tags by presentation and definition, no automatic ambiguous mappings. Evaluate incremental field recovery then actual formal coverage separately; include negative results, overlaps, stale and rejected reasons. Quarterly lag means supplement current SEC daily route; process in existing free Actions, compact output.
Divergence shadow research: for positive split-consistent comparable TTM EPS, D=ln(EPS_now/EPS_prior)-ln(P_now/P_prior), same observation dates as-of filing availability, separate 12m comparison. Equivalent multiple compression 1-(P_now/P_prior)/(EPS_now/EPS_prior). Use revenue/share and operating CF/share growth, margins and debt/liquidity as corroboration, separate negative-to-positive turnaround (no percentage from negative base); sector relative valuations and absolute valuation anchors, not automatic buy. Example EPS 2->3, price 30->33, PER15->11, compression26.67%; rising price can still become cheaper. Research candidates compression 10/20/30%, EPS growth 5/10/20%, horizons 63/126/252 sessions (not validated); evaluate next-session entry and 21/63/126 session outcomes with chronological holdout, same universe and cost/benchmark caveats, no auto-adoption. Compare to existing valuation, earnings-only, price-only controls. Evidence on profitability and earnings momentum: https://www.nber.org/papers/w15940 and https://www.nber.org/papers/w5375; not validation of proposed formula. No paid data, no executable changes, no main merge. Codex: implement field recovery audit before claiming uplift, and divergence shadow evaluator with fixtures, then actual backtest. 

### 2026-11-30 value trap, catalysts, sector models and integration research

Research sources: Piotroski F-score https://www.chicagobooth.edu/review/separating-winners-losers ; profitability https://www.nber.org/papers/w15940 and /w33601 ; distress https://www.nber.org/papers/w12362 ; repurchases https://www.nber.org/papers/w4965 ; insiders https://www.nber.org/papers/w6656 ; revenue corroboration https://rpc.cfainstitute.org/research/financial-analysts-journal/2006/post-earnings-announcement-drift-the-role-of-revenue-surprises . These motivate hypotheses, not validation of this app. Proposed three-valued F-score-like quality features (positive/negative/unknown), report observed count and adverse facts separately, no missing-as-bad or extrapolation from one feature. Test earnings persistence, cash accruals, leverage/liquidity, dilution, gross margin and asset turnover. Distress/going concern and default distinct from temporary losses, industry-specific measures for financials. Catalysts: executed repurchases vs authorization, insider discretionary purchases vs grants/plans, guidance revisions, contracts relative to trailing sales (not all contract value is revenue), restructuring actual savings, commercial milestones vs patent announcements. SEC bulk insider data https://www.sec.gov/data-research/sec-markets-data/insider-transactions-data-sets quarterly for backtest; current filings for live. 2023 repurchase modernization vacated https://www.sec.gov/rules-regulations/2024/03/s7-21-21 ; use existing periodic disclosures rather than assume daily repurchase reports. JPX public TDnet 31-day window https://www.jpx.co.jp/equities/listing/disclosure/tdnet/ ; paid API not allowed; verify permitted access and rate limits before automation. 
Code inspection at 3838361f: UsDisclosureEvidence.confirmedActivity relies on literal phrases, broad negative keyword rejection, contractScale is diagnostic; verified Form4 strict filters can cause misses; MarketActivityAssessment.evidence 60-day horizon, dedup accession/family/date; ParallelValuation selects strongest-quality source per origin and requires two origins, so correlated ratios must not be counted as independent sources. Add reason-coded research observations, separate event quality, economic materiality and price valuation. Do not infer unknown risk as safe. Test 30/60/90/180-day catalyst windows with point-in-time filing timestamps; compare no-catalyst controls, same industry/size/liquidity, 21/63/126-day next-session outcomes. Sector candidates: banks P/B ROE capital; insurance solvency; manufacturers normalized earnings EV/EBITDA; software FCF sales growth dilution; REIT NAV/FFO leverage; cyclicals normalized earnings; biotech runway only exploration. No generic EV/EBITDA for financials. Preserve generic route when sector unknown. Four engines independently nominate, deduplicate by symbol, preserve evidence provenance, risk and valuation confirmation separate; no requirement all four agree, no automatic promotion. Ablation baseline vs each engine vs union; measure incremental formal coverage, candidate precision, benchmark excess, downside, drawdown, duplicates and runtime. SEC FSDS rescue and 5-year divergence actual tests remain outstanding, no new measured counts or executable code this turn. No paid sources, no main merge. Resume latest PR162.

### 2026-11-30 catalyst timing and return magnitude research

Evidence: PEAD literature review https://doi.org/10.1016/j.jbef.2020.100446 ; Japan PEAD https://www.jstage.jst.go.jp/article/tjar/13/1/13_1/_article ; buyback timing https://www.cambridge.org/core/journals/journal-of-financial-and-quantitative-analysis/article/timing-and-source-of-longrun-returns-following-repurchases/3A0AA39EF30BB41483794352CDB40BAC ; insider purchases https://www.nber.org/papers/w6656 ; contract materiality https://authors.library.caltech.edu/records/4j4td-taq61 . Historical effects are heterogeneous, not current app probability estimates. Proposed event study: first public timestamp, original accession/issuer, actual observed ingestion time, timezone/exchange calendar; SEC acceptance is proxy (https://www.sec.gov/about/webmaster-frequently-asked-questions), filings often public 1-3 minutes later; do not use insider transaction date as public date; avoid double count press release and filing. JPX public TDnet 31-day window https://www.jpx.co.jp/equities/listing/disclosure/tdnet/index.html ; older listed-company search/issuer IR/EDINET coverage must be measured, no paid API. SEC bulk insider data https://www.sec.gov/data-research/sec-markets-data/insider-transactions-data-sets for historical study, existing Alpaca/JPX split-adjusted price paths, free Actions/SQLite; verify data access and coverage. 
Study immediate event reaction separately from executable entry at next full trading session close after actual availability (conservative daily-only proxy). Candidate horizons 1/5/10/21/42/63/126/252 sessions. Measure raw and benchmark-relative returns (TOPIX/IWV), median, 10/25/75/90 quantiles, first close reaching +5/+10/+20%, cumulative incidence within horizon with failures retained, adverse -10% and max drawdown, delistings and censoring separate. No future high used as entry, no hindsight peak as realizable return. Distinguish initially priced-in reaction from subsequent drift; matched controls by market/industry/size/valuation/momentum/liquidity and same date, multiple events flag/dedup, not causal proof. Five-year point-in-time chronological train/validation/final holdout (3/1/1 years; purge labels crossing boundaries), group by event/issuer/time, bootstrap cluster uncertainty, report missing/delisted/survivorship bias, fees/slippage and local currency vs JPY. Small sample no numeric forecast; candidate minimum 100 events and 30 distinct issuers, calibrate in validation and freeze. Baseline empirical grouped frequencies/quantiles with shrinkage toward parent group; compare simple regularized logistic for fixed horizons and survival analysis later; Brier score, calibration, interval coverage, out-of-time performance vs no-event baseline. Do not extrapolate unvalidated results. Contract annualized amount/TTM sales, incremental margin, capex, term and cancellation; scenario only, finite contract DCF later. Buyback actual execution/net dilution vs authorization; forecast revision vs last public guidance (not analyst surprise proxy); insider discretionary purchase vs grants/plans. Save event features and outcomes separately. Keep opportunity/valuation/confidence/risk separate, no new formal tier or notification based solely on catalyst probability. No actual new backtest or executable changes this turn, no paid source/main merge. Codex next implement event ledger and first-passage replay fixtures, start Form4 bulk and Japanese guidance feasibility. 

### 2026-12-04 実用APK検証とSEC補完

PR #162の90a21c97から再開。前回の最新市場ジョブ46360898960は11月27日の日本株2,927／3,688（79.37%、割安881・かなり割安5・超割安0）を出力。米国の当日一覧は日時照合不成立。指定された旧実行の成果物は取得一覧に残っていない。

SEC四半期FSDSのSUB、PRE、NUMを照合して同一提出書類・決算期末の連結貸借対照表から標準タグを補完する。Company Factsに提出書類が存在し、対象期末・単位の既存値がない場合に限り適用する。米国会計基準の純資産、資産、負債、現金、普通株式数が対象で、財務値の競合、非連結、同日以降の提出は除外。公開市場再生に接続し、財務行の改善件数を計測する。四半期資料は当日データやAndroid端末への直接配信の代替ではない。米国上場一覧の却下理由を記録し、日付・営業日・時刻の照合は維持する。直接報告された年度EPSを既存の探索判定にも渡すが、正式な通知条件は変更しない。

Build 30（0.6.24-test-separate19、jp.valuehunter.privatewatch.diagnostic19）は2026年12月4日13:55 JSTに生成。ソースはPR #162の9d9fe666、CIのテストマージSHAは95bf70cf903793658a5d59810712969881e6700e。配布アーカイブは https://github.com/osawamas/value-hunter-ai/actions/runs/47269896037/artifacts/15810162636 （保存期限12月11日13:55 JST）。APKのSHA-256は `ad69afb72e014df5faf2db33615d5b86837f3553c7caf93f870019a40103bb5a`。署名・表示名・パッケージ・SDKを生成物から照合した。前回CI成果物とは証明書が異なり、同一パッケージへの更新インストールには既存アプリと同一の秘密鍵が必要。端末での起動、画面点灯、省電力時の更新は実機未確認。

Android単体テスト275件、APKおよび計装APKの生成、SEC補完の合成データ試験、米国再生のコンパイルがローカルで成功。既存UIのエミュレータ検証はAPI 28・35、通知はAPI 28・34・35、米国日次プローブの回帰テストも成功。配布用APKの後に行った変更は米国市場計測用のCI処理に限る。再生処理では取得時に同日照合できた一覧を優先し、手動実行で過去のワークフロー実行IDを指定できる。結果には一覧の由来と対象取引日を出力する。11月27日の実データ一覧5,080件で抽出を確認し、時刻情報を欠く一覧の拒否も確認。四半期SEC資料の補完項目数は正式判定への追加数とは別に扱う。

デザイン引継ぎでは `android-private/app/src/main` を起点とする。画面構成は `MainActivity.java`、起動演出は `SplashActivity.java`、ウィジェットは `BrandLaunchWidget.java`、`res/layout/brand_widget.xml`、`res/xml/brand_widget_info.xml`。既存ブランド画像は `assets/brand_header.webp`、`assets/brand_splash.webp`、`assets/brand_widget.webp`、`assets/launcher_original.png`。テーマとアイコンは `res/values*/brand_theme.xml`、`res/drawable/launcher_emblem.xml`、`res/mipmap-anydpi-v26/ic_launcher.xml`。APKとソースの対応は上記PRとコミットで照合できる。

12月4日の市場CI 47269894636（取引日12月3日）では、日本株の終値3,662／3,689（99.27%）、正式判定2,894／3,689（78.45%）、厳格2,710、柔軟追加184、割安821・かなり割安4・超割安0。未判定795件の内訳は財務根拠不足439、株式異動未確認329、終値欠落27件。90%まで追加427件。探索・EDINET照合からの追加は各0件。米国株は同日18:01（米東部時間）の上場一覧5,075件を検証できたが、DoltHubの全対象取得がタイムアウトし、Alpacaの試験がHTTP 403。正式判定率は未測定。Alpacaへの当日照会終了時刻を無料SIPの遅延時間内に収めるよう修正し、終値確定後のみ当日分を照会する。403の解消とSEC補完による救済件数は次の実測で確認する。

e840f67dではホーム撮影前に通信設定の初回ダイアログを閉じ、4タブの表示を確認するようUIテストを改善。API 28・35のホームを成果物で目視確認（API 35は初回がタイムアウトし、失敗ジョブ再実行で成功）。通知の最新実行47271620309はAPI 28・34・35で成功。US日次プローブは47271620318で成功。配布用の最新APKは12月4日14:09 JST生成、テストマージSHA `ff006e726027f467ada3ceed71df8a10d1bb3be9`、取得先 https://github.com/osawamas/value-hunter-ai/actions/runs/47271620436/artifacts/15811332005 （12月11日14:09 JSTまで）。APKのSHA-256は `edf29273b95d1107d5876fe36a0e1e92974729f5eeabc79901b5add51d627093`。署名のSHA-256は `dda3de74e2490669562408a833d20d64e82db5faeb5956e2fe05ea632092bd07`。従来ビルドの署名鍵なしでは更新インストールできず、元のアプリを残して検証を継続する。

e840f67dの最終市場成果物 https://github.com/osawamas/value-hunter-ai/actions/runs/47271620303/artifacts/15812688086 を確認。12月3日の日本株の値は先行実行と同一（78.45%）。米国株は同日一覧5,075銘柄を対象に、Alpaca無料SIPから終値4,955件（97.64%）。正式判定2,191件（43.17%）、厳格1,455、柔軟追加736、割安141・かなり割安52・超割安7。米国株の全対象取得制限を解除せず、履歴は5年分の期間が3,800件、判定用の照合済み履歴337件。探索候補75件は正式判定と区別。企業開示原本24件試行、有効確認0件。90%まで日本株427件、米国株2,377件。

SEC FSDSの初回ライブ検証は旧URLでHTTP 404のため補完なし。SEC公式ダウンロード一覧の `/files/dera/data/financial-statement-data-sets/` に修正後、ローカルのSEC接続はプロキシでHTTP 403。補完の集計値は修正後の再実測まで未確認。次回は同一一覧・同一価格日のFSDS有無を比較し、日本株はiXBRL欠落と株式異動の確認経路を優先する。四方式の正式統合、200方式の信頼性強化と全市場バックテスト、旧署名による上書き、実機での省電力・画面点灯は残作業。main未統合。追加有料サービス・ランナーなし。

### 2026-12-04 米国株の代替判定とSEC補完の比較計測

PR #162の8a485fa6から再開し、411b4a21を保存。直近120日以内の親会社純資産と株数を照合でき、時価総額が純資産の40%以下、同一年度開示による2年連続の営業CF黒字、健全な資本比率、対象業種および悪材料確認を満たす米国株に限り、既存経路で保留された場合に「割安」まで判定する。株式分割等の確認は必須。日本株、既存の厳格判定、上位通知の条件には変更なし。追加数は `us_simple_asset_added`。SEC FSDS補完の前後で同じ株価・上場一覧・エンジンを用い、補完財務行と正式追加・消失・補完後も未判定の数を分けて記録する。

Android単体テスト276件とAPKのローカルビルド、UIと通知のCIが成功。配布ZIPは https://github.com/osawamas/value-hunter-ai/actions/runs/47277124863/artifacts/15812639482 （12月11日14:54 JSTまで）。Build 30 `0.6.24-test-separate19`、APK SHA-256 `0896b8f687026f33488bd1530eeafc47c53f6c4d6feb21c823d4a73b0924ecb2`。ソース411b4a21、CIテストマージSHA `ed1bcc4d42984ed7faaaeb72effddbd42612a173`。配布版の署名は前回CIと異なる。元の署名鍵が利用できることを確認できていない。ローカルの継続ビルドには既存のローカル署名鍵を再利用可能だが、過去のCI署名とは別。端末の自動バックアップはManifestで無効化されているため、データを保持した更新にはまず旧署名鍵の確認が必要。

市場CI 47277124883で、前回と同じ12月3日・米国株5,075銘柄の正式判定は2,191→2,194（43.17→43.23%）。厳格1,455、柔軟739、終値4,955、割安144・かなり割安52・超割安7。新規3件はいずれも簡易資産評価。米国株の未判定2,881件の主な排他的理由は利益または純資産が非正932、親会社純資産欠落405、財務または識別情報不足392、割安評価に必要な根拠不足329、株数不足210、株式分割保留158、終値欠落120、優先株あり115。重複を許す条件別集計では営業CFと売上高の組が不足1,090件。営業CF利回りの閾値を緩和する影の比較は追加1件で、正式採用は保留。JPXは同日2,894／3,689（78.45%）、終値3,662件と前回同値。米国市場の探索候補75件は正式判定に加えていない。70%まで1,359件、90%まで2,374件。

SEC FSDSの2026年第3四半期ZIPは公式URLから1件取得・抽出に成功し、248発行体の候補を確認。既存配信で採用できた補完行は0、同一データでの前後比較は2,194→2,194。決算期末が同一でも提出書類が異なる場合に補完候補を排除していたため、重複キーを提出番号と期末の組に修正。既存値上書きなし・別提出書類補完・不明提出番号拒否を小規模Javaデータで検証。修正後の全市場効果は未実測。次の優先は営業CFと売上高セットの欠落を個別に分類し、財務悪化と未知を区別できる営業CF単独経路を比較すること。

隔離したAPI 35エミュレータで旧ソースのローカル署名APKをインストールしたが、OS起動が完了せず、データ保持を含む更新検証は未完了。新CI証明書と旧CI証明書の指紋の不一致は実ファイルで確認済み。既存アプリのアンインストールや署名鍵の公開は行わない。追加費用0円、main未統合。

### 2026-12-04 米国株の独立評価経路

5268298cから再開。b814c8f3で、既存の完全財務行を作れないときもSEC照合済みの年度EPS、営業CF、売上、親会社純資産、現金を独立して保持する。原則として米国会計基準・米ドルで同一提出書類、株数は同書類の表紙、FCFは同じ通期の営業CFから有形固定資産取得支出を控除、ネット現金の下限は現金から総負債を控除。過去3年EPS中央値も算出。1株当たりEPSの経路に株数は不要。株式分割、事前提出日、指標の鮮度、業種、確認済み悪材料を確認する。抽出方式は既存のCompany Factsと修正済み四半期資料を共用する。

既存方式で保留された銘柄にのみ新方式を適用。営業CFと売上の両方の存在は共通要件にしない。FCF、現金下限、および直接EPSの厳しい条件を満たす場合だけ正式採用し、割安は第一段階まで。確認済みの指標が相反する場合、暫定推定を診断に残す。診断に経路別の算出可・正式追加・暫定件数、重複、暫定銘柄の倍率サンプルを記録。業種別PSR・利益率の範囲推定、業績乖離、SIC別の独立相対比較は新経路で未実装。既存の同業比較経路は利用可能。

Android単体277件、純Java再生コンパイル、米国日次プローブを確認。親会社純資産と売上を持たないケースのFCF救済、株式分割後の保留、金融業への正式判定不適用は合成データで確認。全市場CIは47287010643で、同一入力に対して追加経路無効版とFSDS無効版を個別に比較する。既存署名鍵は引き続き未確認。main未統合。

実測 [47287010643](https://github.com/osawamas/value-hunter-ai/actions/runs/47287010643/artifacts/15820195378)。2026-12-03 米国株5,075、終値4,955、厳格1,455、柔軟753、正式2,208（43.51%）。割安157、かなり割安52、超割安7。前回2,194との差は14。同一入力で独立評価を無効にした比較は2,196、有効で2,208。独立経路の正式追加12件は現金下限10、FCF2。残り2,867件。70%まで1,345、80%まで1,852、90%まで2,360件。

暫定評価は重複除外で1,078銘柄。経路別（重複あり）はPBR相当850、PSR629、営業CF302、現金下限261、FCF188、報告EPS156、正常化EPS95。評価の矛盾0件。FSDSは1 ZIP・248発行体を抽出したが、提出番号と決算期末の修正後も採用行0、正式追加0。同日日本株は2,894／3,689（78.45%）、終値3,662。次段階は取得できたPBR相当・PSR銘柄の同業比較用参照群を構築し、業種別に経済的な根拠を検証する。暫定を正式へ一律に昇格しない。

今回のソースから自動生成された署名付きBuild 30の成果物は https://github.com/osawamas/value-hunter-ai/actions/runs/47287010568/artifacts/15818277773 （12月11日16:11 JSTまで）。APK SHA-256 `70bd428325051b57e3cb573e049c9a5813ac930d96533f85588eb3610320b671`、テストマージSHA `79cdfed5ea3b6fc3e6b493df6c54076fe86baeff`。旧CI証明書と異なるため、更新用の配布には使わない。UI検証成功。通知はAPI 28・35成功、API 34は無音・画面点灯・再起動履歴等の検査を通過後に計装プロセス異常終了、対象ジョブの再実行も接続失敗。追加費用0円。

### 2026-12-04 米国株の段階的価値推定

683d6ffeから8a9e22a4へ。既存正式判定の後に、財務項目ごとの倍率、同業順位、価値推定範囲、必要年間利益及び必要利益率を評価する。基準群は取引日と分割を照合したSEC財務で、正式判定の有無を問わない。同一CIKの複数株式クラスは参照群から除外し、新経路での正式移行も保留。同一4桁SICの比較先5社以上を優先し、2桁へ拡張する場合は20社以上を要求する。金融・一部公益・資源業は新しい一般企業向け基準の対象外。売上・親会社帰属利益の照合は同一年度・同一提出書類。正常利益率とPERの四分位点から価値の上下限を推定し、本人の収益性を確認できなければ範囲は暫定扱い。

複数指標の統合では同じ情報に由来するEPS・正常化EPS、営業CF・FCFなどを同一根拠として扱う。逆方向の根拠、財務リスク、売上高成長などを照合し、「割安」「割安非該当」への正式移行を分ける。新規割安は第一段階まで。全市場成果物に段階別件数、閾値の比較候補数、銘柄別倍率・順位・財務リスク・信頼度・保留理由を保存する。総合一次評価は正式判定、暫定評価、照合済み株価パターン分析の集合和。終値のみは対象外。既存取得データとエンジンを再利用し、日米の取得方式と通知経路の変更はなし。

単体279件、Java再生コンパイル、ローカルAPKビルド完了。同業割安・非該当、参考価値、分割、同一CIK除外を回帰テスト済み。前回の実測に銘柄別財務キャッシュが含まれていなかったため、市場CI 47298180634を一度実行し、新段階の有無を同じ入力で比較。旧署名鍵は未確認。追加費用0円、main未統合。

8a9e22a4の初回米国実測は取引日切替後の03:02時点の一覧を日付・時刻照合で除外。4af533d5で同一ブランチの期限内成果物を最大5件探し、同一取引日・受付時刻を検証した過去の一覧を再利用する。実測47299646693で12月3日・5,075銘柄・終値5,070を照合。前回は終値4,955だったため前回との差+29を全て新方式の効果としない。同じ今回の入力では段階的方式なし2,212、あり2,237（+25）。総合一次4,794（94.46%）、正式2,237（44.08%）、厳格1,459、柔軟778。割安158、かなり割安52、超割安7。70%まで1,316、90%まで2,331銘柄。

新段階の正式追加25件は割安2件（複数指標1、純資産の大幅割引1）、非該当23件（同業倍率16、価値範囲7）。企業価値範囲を算出433銘柄、暫定1,058銘柄、矛盾0件。PSRが同業下位10/20/30%、比較先5社以上の条件に該当したのは116/187/227件、比較先20社以上では60/101/124件。閾値候補は正式採用数ではない。残る主な正式未判定は利益または純資産が非正906、親会社純資産欠落410、財務または識別不足406。業績と株価の乖離・金融業向け個別基準・新しい200方式比較は今回の新経路では未実装。日本株は2,894／3,689（78.45%）。実測 https://github.com/osawamas/value-hunter-ai/actions/runs/47299646693/artifacts/15825279057 。

署名検証済みBuild30（8a9e22a4）のZIP https://github.com/osawamas/value-hunter-ai/actions/runs/47298180818/artifacts/15821629836 、12月11日17:32 JSTまで。APKのSHA-256 `7fdeaa7eaf018c85e7877faf08f24c4abd35459888ea79ae6828d6881cdd307b`。旧版と署名が異なり実機での上書きは未検証。最終ソースのUI・通知API28/34/35・米国日次のCIは成功。次回は暫定銘柄の市場外検証と業種別の独立指標を優先。main未統合、追加費用0円。

### 2026-12-04 保存済み市場データでの追加比較と更新用署名

f1b618fbから再開。米国株の最新実測は上記47299646693の正式2,237／5,075（44.08%）、一次4,794／5,075（94.46%）。未判定2,838。再取得を行わず、成果物の暫定1,058銘柄を `android-private/tools/compare_staged_artifact.py` で一括比較。直近赤字812、財務リスク保留406、純資産非正フラグ182、営業CF悪化153、開示リスク28（重複あり）。残りの候補比較ではPBR 0.4／0.5／0.7倍以下が66／82／121、PER 6／8／10倍以下が6／6／7、業種相対PSR下位10／20／30%が26／36／40。価値範囲下限に対する割引46、上限に対する割高41、逆算必要利益率5%以下61。営業CFとFCF、純資産又は売上との複合では赤字企業を14／13／12（営業CF利回り8／12／15%、FCFと価格倍率の制約あり）。各件数は重複する比較候補。これらは正式追加数ではない。保存成果物に株式クラス・元の貸借照合・株価履歴の全入力がないため、正確な追加件数又は株価履歴複合の反実仮想は未実測。

一般企業の赤字時に、株式クラス・財務リスク・健全な貸借を照合し、営業CF利回り約12%以上、FCF利回り8%以上、PBR又はPSR 0.85倍以下、反対方向の倍率なしを満たす場合、「割安」までの経路 `loss_with_cash_discount` を追加。既存の上位判定と日本株経路を変更していない。Android単体280件、ローカルAPK、純Java再生コンパイル成功。本変更の市場CIは既存実測を再利用するため起動していない。

`android-private/tools/sign_compatible_apk.sh` で旧署名鍵を手元に保持したまま再署名。参照APKとパッケージ・versionCode・署名証明書を比較し、一致した場合のみ更新用APKを出力する。ローカル鍵で一致確認、前回CI署名を参照すると不一致で出力されないことを実ファイルで確認。既存端末の鍵の所在・更新インストールと保存データ保持は未確認。署名鍵がない限り既存アプリを削除しない。ダウンロード用APKは上記の検証済みBuild 30を確保済み。main未統合、追加費用0円。

### 2026-12-04 米国株の推定割安候補と通知

ac92896dから26d20bb8へ。Androidの同一日・終値ハッシュ照合済みSEC財務ワーカーで推定割安を再計算し、候補の根拠、評価日時、終値・円換算・購入株数・購入額、評価経路、信頼度、財務リスクを内部AtomicFileへ保存する。正式判定済み銘柄を除いた集合から候補を抽出し、100株購入可能な銘柄を先に並べる。従来の米国株候補一覧とは別に通知設定から一覧と明細を表示する。割高方向の証拠や重い財務悪化を検出した銘柄を保留。株価分析単独は推定一覧に限り、財務に同業価値範囲・株価又は企業活動の裏づけがある予算内候補を通知に使う。通知は独立設定、初期オフ、1米国取引日1件、同じ銘柄は直近3暦日の再通知を抑制。既存の無音・点灯・履歴と受領記録を利用し、正式判定の通知を先に処理する。推定は正式判定数や三段階に合算しない。

単体282件とローカルAPKビルド成功。合成データで株価単独の通知不可、財務と株価の複合、予算、100株優先、重大リスク除外をテスト。市場候補数・評価経路別件数はCI 47342359239で一括計測。元の市場成果物には候補ごとの原始株価と企業活動裏づけが揃わないため、クリップだけから新機能の全経路件数は推定しない。旧署名鍵・実機上書き未確認。main未統合。

26d20bb8の推定割安入りBuild 30は https://github.com/osawamas/value-hunter-ai/actions/runs/47342359285/artifacts/15844982171 。2026-12-04 22:19 JST、保存期限12月11日22:19 JST。APK SHA-256 `66f432fca3f588acb9bcae27aded874e22ad2f2b92ab81654059f68463a7b6a7`、テストマージSHA `7c9ef39395059277cdf8e592dc09e4f3f285a5ff`、証明書 `462fcb0c0ceb3bd7679738282093573f904ba49073e10c75aa803c5d71b3fa1a`。旧CI版とは署名が異なるため既存端末の更新は元の鍵が必要。追加費用0円。

市場実測47342359239成功。12月3日の米国株5,075銘柄・終値5,070。正式2,241（44.16%、前回2,237から4件、赤字時CF・割引経路の実測4件）。割安162・かなり割安52・超割安7。総合一次4,795（94.48%）。推定割安140（財務134、株価5、複合1）、うち予算と裏づけを満たす通知候補1。その他一次2,414、一次未到達280、正式未判定2,834。日本株同日2,894／3,689（78.45%）。成果物 https://github.com/osawamas/value-hunter-ai/actions/runs/47342359239/artifacts/15846359114 。70%まで1,312銘柄。

ブランドUI API28・35、既存通知API28・34・35成功。API34は初回の再起動後に計装接続が止まり、失敗ジョブのみ再実行して成功。推定割安の候補算出、通知条件、予算判定は単体＋市場再生で検証。推定割安の自動評価日から実機で実通知を受けるまでの連続確認、旧署名での更新インストールは未検証。APKと署名指紋は上記。次回は候補と正式通知が同一銘柄で時系列に切り替わる実機確認を優先。main未統合、追加費用0円。

### 2026-12-04 日米一括比較・推定通知件数の設定

cc144931からc120aaedへ。前回市場成果物の正式未判定2,834銘柄に理由が全件あることを確認。非正財務904、親会社純資産欠落410、財務・識別不足406、根拠不足323、株数不足279、分割保留160、優先株115など。暫定1,054銘柄の重複ありのリスクは直近赤字808、財務リスク406、純資産負値182、CF低下153、悪材料開示28。保存済みスナップショットに対する一括比較では、低PBRの候補上限65／81／120、低PER6／6／7、低PSR相対順位26／35／39、価値範囲割引46・上限超41、必要純利益率5%以下59だった。元財務・株式クラス・比較可能性の追加検証前の件数で、正式加算しない。新しい市場成果物には、未判定銘柄ごとの財務項目の有無、株数・業種・価格履歴の照合有無を理由と併記する。

米国株は健全な貸借付きの純資産と営業CFの割引、売上が急成長しておらずPSRと営業CF倍率が共に高い場合の非該当を追加し、反対方向の根拠を確認。日本株は営業CF欠落でも2期の営業利益が維持され、純資産に大幅な割引がある場合のみ第一段階の判定を許可。同一株数基準等の既存条件を維持。推定割安通知はOFF／1／3／5／該当する新規候補すべての選択式。旧設定ONは1件を継承し、初期値はOFF。日別件数、当日重複、直近3日間の同銘柄抑止を保存。評価・通知の優先順序は正式を先とし、候補の除外を予算、財務根拠、補強不足、低信頼に集計。

ローカル単体283件、純Java再生コンパイル、APK・計装APKを生成。通知のエミュレータテストに推定候補選択から実際の投稿・履歴確認、OFF、3件、全件可、抑止、重複排除を追加した。市場とエミュレータの結果は47348379036／47348378920で確認中。main未統合、追加費用0円。

c120aaedの署名付きBuild 30生成・署名検証済み。https://github.com/osawamas/value-hunter-ai/actions/runs/47348379159/artifacts/15849725837 （12月11日22:55 JSTまで）。APK SHA-256 `4fa908b9e8fc2d262c8eb4f0de2954c31784bc4dfa0eb469cf4bce836279dff4`、CIテストマージ `c9c8c3da7cf3e064b32508e3e05bf77fbf3499ca`、証明書 `aa3ab869f2fe77edc172c51bd6285c17a57dc25cf6c1550a0c7af59df4e19414`。旧APKとは署名が一致しない。旧署名の秘密鍵と実機更新は未確認。相互に異なるCI版の上書き用として案内しない。

市場CI 47348379036成功。12月3日米国株の5,075銘柄・終値5,070・正式2,241（44.16%）・総合一次4,795（94.48%）・三段階162/52/7はいずれも前回同値。今回の新追加ルートは両市場とも0件。既存段階的ルートの同一入力比較は2,212→2,241（29件）。日本株も同日2,894／3,689（78.45%）、三段階821/4/0。米国株未判定2,834銘柄で項目有無を新規出力。重複ありで親会社純資産1,570、営業CF1,330、現金1,327、EPS1,186、売上921、FCF897、年度利益877。対応する株数基準付きは純資産1,141、営業CF1,048、売上730。財務項目の存在と割安の根拠は区別した。同じ閾値を反復せず、次回は負値の評価と株数・財務時点の照合を優先する。成果物 https://github.com/osawamas/value-hunter-ai/actions/runs/47348379036/artifacts/15851286310 。

推定140件・通知適格1件。一次除外は裏づけ不足120、信頼度基準未到達14、財務割引根拠なし5、予算での一次除外0。財務リスクは候補抽出段階で別に除外されるため、この140件の内訳に含まない。既存と新規の通知テストはAPI28/34/35すべて成功。新試験は模擬候補を使って実際のAndroid通知と履歴へ接続し、OFF、3件、全件可、通信停止、日付を跨いだ重複抑止を確認。実機での実市場データ取得から通知までの連続動作と旧版上書きは未確認。追加費用0円、main未統合。

### 2026-12-04 保存済み米国株の保留条件比較と推定参考通知

aa1be907から継続。全市場の再取得は行わず、実測成果物15851286310の正式未判定2,834銘柄を `android-private/tools/compare_us_evidence_gates.py` で一括比較。純資産・株数1,141銘柄と営業CF・株数1,048銘柄の重複983。記録済みの正の倍率はPBR829・営業CF倍率291。主要保留「利益又は純資産が非正」はそれぞれ873・852。分割保留は24・30。元の株式クラス、財務項目の詳細な時点、照合済み年度系列などは圧縮成果物のみで復元できない。

PBR0.3/0.5/0.7/1.0以下は65/137/217/341、PER5/8/10/12以下は28/37/44/58、営業CF利回り8/10/12/15%以上は183/155/132/110、FCF利回り5/8/10/15%以上は111/86/67/35。カウントは指標別で重複あり。PBR0.5または営業CF利回り12%を固定して、財務リスク、直近赤字、同業の裏づけ、反対方向の倍率を診断上だけ無効化した。全条件2/0、直近赤字だけ無効55/13、同業条件だけ無効6/2、財務リスクと赤字を両方無効82/60、全条件を無効137/132。これらはPBR群／営業CF群の診断通過件数であり、採用件数ではない。高い正式追加を示す組み合わせはリスク・反対根拠を一緒に無視するため不採用。正式判定の条件は維持。業種順位10/20/30%、正常化PER、PSR、現金下限を含む再現可能な比較を同スクリプトに保存。

推定参考通知に限り、PBR 0.30倍以下、時価総額／FCF 6.66倍以下、時価総額／純現金下限 0.75倍以下を採用。赤字企業のPBR単独は保留し、FCFにはより深い割引と営業CFの裏づけを要求。財務悪化、開示リスク、反対方向の倍率、予算、通知設定・重複抑止は引き続き適用。単独根拠は通知文に明記し、信頼度の点数と正式判定を変更しない。保存済み暫定の財務条件のみではPBR2・FCF7・純現金10、重複なし19件。予算・他経路・通知履歴まで照合した追加通知数は未計測。

単体284件成功。通知件数や正式判定の実市場の大幅な改善は確認できていないため、全市場再取得・APK新規生成・既存UI検証の再実行は行っていない。保管済みの署名付きBuild30は上記c120aaed。この追加参考経路は既存ダウンロードAPKに含まれない。旧署名鍵・保存データを保持した実機更新は未確認。次回は元の同日入力で参考通知の予算・重複込みの検証を優先。main未統合、追加費用0円。

### 非正値企業の回復評価と参考通知入りAPK

289245f2から継続。米国株の赤字企業に対して、同一提出書類・同一年度の売上、営業CF、設備投資を照合し、前年度FCFも保存する。売上維持、営業CFとFCFの改善、健全な貸借、反対方向の倍率なしを前提に、赤字縮小・利益率改善・FCF割引と、3年EPS中央値・前年度黒字・FCF割引の二経路を第一段階へ接続。重大リスクを無視しない。市場の新規正式追加数は未計測。

保存済み成果物15851286310を再利用。赤字又は純資産負値の暫定銘柄872件に対して、過去利益倍率3、資産割引71、事業価値割引65、CF倍率41、計165銘柄（15銘柄が複数方式）。事業価値上限より割高方向22銘柄。いずれも調査候補。赤字縮小・財務改善・株価との乖離は元の時系列なし、正式・推定・非該当の新規件数は未測定。参考通知19件の銘柄別価格・為替・端末通知履歴は成果物にないため実市場の最終適格数を確定できない。全市場再取得を省略。比較手順は `android-private/tools/compare_us_recovery_snapshot.py`。

候補の保存から通知判定に至る処理を実ワーカーと計装で共用。単独PBR推定候補を使い、候補ファイル、初期OFF、上限、停止時の抑止、当日・翌日重複、および履歴の「推定割安・単独指標」表示を検査する。Android単体285件・純Java・計装コンパイル成功。既存三段階通知、見た目、追加費用0円、main未統合。UI引き継ぎは既存の画面・ブランドパス一覧を参照し、推定通知の状態・履歴は評価文言と分けて扱う。

6bac25ddの単独根拠参考通知・赤字回復評価入り署名済みBuild 30を確保。https://github.com/osawamas/value-hunter-ai/actions/runs/47355919381/artifacts/15851682678 （12月11日23:38 JSTまで）。APK SHA-256 `2b9064cceabde66ac33bf72a4af6f82f70a9959df6b3767fc406e0d4633460e4`、署名証明書 `5fd4a74b9e9dc3722adf250a3caade6a9ed6b34b2a014fe4aef137180be6e8a5`、minSDK26。旧版とは別証明書。旧版署名鍵と端末の更新・データ保持は未確認。市場ワークフローを起動せず、APK生成と通知計装だけを個別起動した。

UI制作への引き継ぎ箇所は `MainActivity.showEstimatedValue`（一覧・詳細）、`UsEstimatedValue.detail`（通知／詳細の文言）、既存の `assets/brand_*.webp` と `res/layout/brand_widget.xml`。正式3段階と推定を別表示し、評価日・単独指標・信頼度・情報不足・予算条件を維持すること。 `UsSecFinanceWorker.publishEstimated` と `notifyEstimated` が保存と通知の接続、`ScanWorker` と `NotificationHistory` が通知・無音・画面点灯・重複抑止を担う。

通知CI 47355926255でAPI28・34・35すべて成功、3件すべてで `US_ESTIMATED_DELIVERY_AND_LIMIT_OK` を確認。単独PBRの模擬候補を実ワーカーの保存と投稿の接続に渡し、端末ファイルと通知履歴を確認した。実市場データからの定期実行・端末固有の点灯・旧版上書きは未確認。市場基準は12月3日・米国正式2,241/5,075（44.16%）、一次4,795/5,075（94.48%）、日本正式2,894/3,689（78.45%）。旧市場成果物の推定140件の予算による一次除外は0件だったが、19件の端末ごとの履歴・当日上限を含む実配信適格数は未測定。これ以上全市場を取り直さず、このBuild 30を機能検証版として確保した。

### 第一弾機能完成候補と対象限定の米国株検証

3a234fbcから継続。既存の保存済み診断から回復候補165と単独指標の参考通知候補19を再現。cb847a58と0604769dで照合済み取引日の上場一覧、保存済みのリスク・保留状態、対象のみのSIP終値・株式異動とSECを使う限定再生を追加。12月4日朝の上場一覧が保存された成果物と、12月3日の評価本体が混在していたため、一覧を別の同日成果物の照合済みペアから取得する。最初の対象限定ジョブは日付不一致で保留し、APKは生成成功。2回目は評価のみで再ビルドを省略。全市場の価格・株価履歴は取得しない。端末ごとの通知履歴は測定対象外。

第一弾機能完成候補はcb847a58の署名付きBuild30 `0.6.24-test-separate19`（minSDK26）。取得先 https://github.com/osawamas/value-hunter-ai/actions/runs/47358371163/artifacts/15853498864 （12月11日23:52 JSTまで）。APK SHA-256 `211d873a881d7bf364c4e9aaa4726f44fe1cd721ce386277fb1c99fa597a6858`、証明書 `ead397bb6cc2d69c1b2c50bd2113db2bb6865466e30ccfdea9f8f46e6915b7f6`。Androidソースは前回検証済み6bac25ddと同じ。単体285件とAPI28/34/35の保存・無音通知・履歴検証の成功結果を再利用。実機の定期実行・画面点灯・旧版上書きは未確認。旧ダウンロードAPKとは別の証明書。旧署名鍵を保持している場合は `android-private/tools/sign_compatible_apk.sh` で参照APKのパッケージ・バージョン・証明書を照合してから同じ鍵で署名する。今後は同じ鍵をローカルで保管して署名を継続する。旧鍵がない場合、同じパッケージの旧データを維持した上書きは不可。別端末など既存版のない環境で新規インストールできるが、旧版のデータ移行は未検証。

評価方式の確認。矛盾発見型は `PriceFirstDiscovery` の財務・価格・相反シグナルの分類としてAndroidで動作し、探索分類自体から正式判定へ加算しない。企業変貌型は `UsSecFinanceWorker` が開示原文を確認し、`UsDisclosureEvidence`・`MarketActivityAssessment` が評価に使う。反常識型は営業CF、純現金、非正値企業の回復等の代替評価としてAndroidに接続。進化型・神頼みは `MarketActivityAssessment.explore` の再現可能な探索抽出までAndroidに接続し、ルール200本の探索・学習・評価は `price_first_rule_search.py` の研究側。4方式を一つの新エンジンとして再構築していない。

デザイン引継ぎは `android-private/app/src/main/java/jp/valuehunter/privatewatch` の `MainActivity.java`・`SplashActivity.java`・`BrandNav.java`・`BrandHeader.java`・`BrandLaunchWidget.java`、`assets/brand_{header,splash,widget}.webp` と `assets/launcher_original.png`、`res/layout/brand_widget.xml`・`res/xml/brand_widget_info.xml`・`res/values*/brand_theme.xml`・`res/drawable/launcher_emblem.xml`・`res/mipmap-anydpi-v26/ic_launcher.xml`。推定一覧は `MainActivity.showEstimatedValue`、明細は `UsEstimatedValue.detail`。判定種別、評価日、予算、根拠と推定表示は維持。現存の日米実測は米国正式44.16%、一次94.48%、日本正式78.45%。main未統合、追加費用0円。

対象限定CI 47358638611成功。12月3日の回復165・参考通知19（重複15、合計169）で日次終値169件・同日為替・株式異動を確認。回復165件は主体・財務行を全件照合（SEC取得330件）。赤字縮小/FCF方式0、正常化EPS/FCF方式0。既存の財務リスク等で84件、回復条件が成立しない81件。新方式は第一段階のみのためこの二方式による非該当への昇格は0。市場全体での新規推定候補は再計測していない。参考19件の予算確認は100株17件・1株2件・予算外0件。端末履歴・クールダウンを含む最終通知件数は未確認。保存・無音・履歴・停止・重複・上限は同じAndroidソースの通知CI 47355926255でAPI28/34/35を確認済み。実データで定期実行から正式昇格の通知まで通しの実機確認は未実施。限定結果 https://github.com/osawamas/value-hunter-ai/actions/runs/47358638611/artifacts/15853417107 。より緩い条件の反復や新評価エンジン追加には進まず、APK候補を確保して機能面を引き継ぐ。

### 第一弾の最終監査とビジュアル制作への引継ぎ

機能ソースは `42bfa0e62d82b244463a27d4c36ccf0ed7f2a51b`（PR #162のAPKビルド時点）。米国の評価済み銘柄が、代替経路で正式判定へ進んだ後も最初の保留集計に残り、`UsDailyWorker.applyFinancialScreen` の整合性チェックで評価結果が拒否される不具合を修正した。未確定行は最終結果が決まった時点で一度だけ数える。別経路で正式判定が成立しても、従来経路で必要な株数基準の再確認は継続する。評価式、閾値、照合条件は変更なし。既存端末の古い集計は保存済みの終値・財務・為替・株式異動を再利用して再計算する。設定・通知履歴・受領記録に対する移行や削除は行わない。

日米自動監視は `MarketWatchApplication` と各WorkManagerワーカーを入口とする。日本は `JpxWatchWorker` → `JpxDailyCheck`・財務・権利照合、米国は `UsDailyWorker` → `UsSecFinanceWorker` → `UsDeviceFinancials`・`UsDailyWorker.applyFinancialScreen`。米国は取引日・終値ハッシュを照合し、正式通知を先に試み、同じ画面結果から推定候補を保存・通知する。正式判定済み銘柄は推定候補から外れ、過去の推定通知履歴は残る。推定と正式の受領キーが独立しているため、推定通知の履歴は正式判定時の通知を抑止しない。正式側の通常の発掘・昇格条件と重複抑止は適用する。計装には同一銘柄の推定履歴、正式通知、正式投稿失敗後の再試行確認を追加した。共通の配信・受領は `ScanWorker`、履歴は `NotificationHistory`、読込・リンク起点は `RecentAlertsActivity` と `NotificationOpenActivity`。米国のスナップショットは `UsDailyWorker.writeSnapshot` のAtomicFileで置き換える。

UI制作の起点は `android-private/app/src/main/`。Javaファイルは `java/jp/valuehunter/privatewatch/` 以下。

| 領域 | ファイルと接続 |
|---|---|
| ホーム・相場・設定 | `MainActivity.java` のプログラム生成レイアウト。更新・通信制御は `MarketNetwork` と日米ワーカー、推定一覧は `showEstimatedValue`、明細は `UsEstimatedValue.detail`。 |
| 下部メニュー | `BrandNav.java`。ホーム・相場は `MainActivity` の `focus`、通知は `RecentAlertsActivity`、診断は `DebugDiagnosticsActivity`。縦長・低い画面と文字拡大で固定位置・文字切れを確認する。 |
| 候補・通知履歴・診断 | `CurrentCandidatesActivity.java`、`RecentAlertsActivity.java`、`DebugDiagnosticsActivity.java`。通知タップは `NotificationOpenActivity.java`。当日と過去3日、銘柄名、正式三段階、推定の表示を保つ。 |
| ヘッダー・ロゴ | `BrandHeader.java`、`BrandEmblem.java`、`CopperWaveDrawable.java`、`assets/brand_header.webp`。 |
| 起動画面 | `SplashActivity.java` の `SplashArt` が `assets/brand_splash.webp` と発光・文字を描画し、通常2.35秒後に `MainActivity` を起動する。OS側テーマは `res/values/brand_theme.xml` と `res/values-v31/brand_theme.xml`、入口は `AndroidManifest.xml`。 |
| 文字・配色 | `MainActivity.java` 冒頭のアイボリー `#FFFBF6`、ネイビー `#091B2E`、銅色 `#D79B72`。ヘッダー、ナビ、起動画面に個別設定。見出しはAndroidの太字serif、本文は既定書体、スプラッシュ補助文字はsans-serif／sans-serif-medium。 |
| アイコン | `assets/launcher_original.png`、`res/drawable/launcher_emblem.xml`、`res/mipmap-anydpi-v26/ic_launcher.xml`、`res/values/brand_icon_colors.xml`。生成定義は `android-private/app/build.gradle`。透過、テーマ別の表示、表示名「他力本願寺VH」を確認する。 |
| 2×1ウィジェット | `BrandLaunchWidget.java`、`assets/brand_widget.webp`、`res/layout/brand_widget.xml`、`res/xml/brand_widget_info.xml`、`AndroidManifest.xml`。2×1、最小110×40dp。クリック先は `SplashActivity`。 |

ビジュアル変更時はWorkManagerの予約、通信停止・Wi-Fi条件、設定の保存先とキー、正式・推定の区分、株数・10万円予算、通知チャネルの無音設定、通知タップ先、受領キー、重複抑止、端末保存の履歴・スナップショットを保護する。パッケージ `jp.valuehunter.privatewatch.diagnostic19` と署名は更新時の前提。既存のアプリデータを消す操作は行わない。

署名付きBuild 30はCIデバッグ署名。旧版の署名鍵が利用できる証拠は確認できていない。旧端末にインストール済みのAPKと証明書が一致する鍵を手元で使用できる場合は `android-private/tools/sign_compatible_apk.sh` でパッケージ・バージョン・証明書を検査してから上書き用APKを出力する。一致する鍵が得られない場合は旧アプリを保持し、同じパッケージが存在しない別端末等で検証する。旧端末からの保存データ移行は未検証。今後の継続更新用の鍵は利用者側で安全に保存する。

実機ではAndroid 9のHuawei端末、OUKITEL、AQUOSで消灯・Doze・省電力設定・再起動・通信復帰を含む日米の自動実行、無音と点灯、推定後の正式通知と履歴、同じ署名での上書きとデータ保持を一度に確認する。APIレベルやOSの制限による遅延・点灯の可否は実機条件に依存する。現在の実測基準は2026年12月3日、日本正式2,894/3,689（78.45%）、米国正式2,241/5,075（44.16%）、米国一次4,795/5,075（94.48%）。今回の監査で市場再取得は行わず、正式90%の改善は次工程。追加費用0円、main未統合。

修正版の署名付きBuild 30は `0.6.24-test-separate19`（versionCode 30、minSDK 26）。2026-12-05 00:03 JST生成、2026-12-12 00:03 JSTまで保存。署名・パッケージ・ブランド資産をビルドCI 47360369160で検査した。成果物ZIP内に `SOURCE_SHA.txt` と `APK_SHA256.txt` がある。クラウド端末からのZIP再取得は接続先へのHTTP 403で未確認。ZIP自体のGitHub記録のSHA-256は `1bd8c003a29d7c50664361fb7b8c562fdd9c762cbab3bf71490aad332ae9ca4d`。旧候補に代わる取得先 https://github.com/osawamas/value-hunter-ai/actions/runs/47360369160/artifacts/15855581323 。

ローカル単体285件成功。新しいテストで財務の一次保留と独立評価による昇格が重複集計されないことを確認した。ブランドUIは既存のスクリーンショット検証 https://github.com/osawamas/value-hunter-ai/actions/runs/47348379001 を参照し、今回のUIのファイル差分はない。

通知CI 47360070870はAPI 28・34・35すべて成功。模擬銘柄METERの推定割安が履歴に入ったあと、同じ銘柄の正式「かなり割安」の通知投稿が一度失敗し、再試行で正式通知と履歴が残ることを確認した。無音・点灯・再起動後の履歴と重複防止・通信復帰の既存シナリオも成功。同CIは機能コミット `cd2f2acc` を使用し、最終APKとの差分は株式異動の厳格経路を既存の再確認対象として維持する処理と引継ぎ文書。最終APKソースの単体テストは285件成功。通知CI https://github.com/osawamas/value-hunter-ai/actions/runs/47360070870 。

### 2026-12-06 正式採用 CINEMATIC OPENING III のAndroid統合

PR #162 の `bfde5c6d958d3f400bd72971c47efc452e98ba98` を基準に、同梱の移植用HTMLとSplashActivityを適用。941×1672の描画面、エンブレム・地球・アプリ名の順次登場と既存フレアの数・速度・描画を維持した。5.4秒の演出後、実際の完成フレームから約1.2秒再生してホームへ遷移する。ローカルWebViewで外部通信と外部遷移を禁止。縦横回転で同じ描画を維持し、バックグラウンドでホームを起動しない。描画異常と前景12秒の未完了時は既存 `brand_splash.webp` に切り替える。

添付の完遂指示書2点は同一（SHA-256 `f706d7fbbe747aae0a85a166a6739f2762b94b8bd4f91f92add34cb9b73e8b15`）。正式ZIPとAndroid移植ZIPは添付 `SHA256SUMS.txt` と一致。採用原本HTMLのSHA-256は `b8371dbd7951fc430d1162af66a0aab3212fa1962d3c3cb3f5649ecff3503606`、原本WebPは `2b88c4a2a57e85b64ac5d7ad0192f740a7de94e8e021731280709739c826c0dc`。埋め込み画像を復号して原本とバイト一致を確認した。Android版 `assets/brand_cinematic.html` は `fedc7c31a84997a48feb67dd31b5fc2bcef8ed9912e87648199931bd33246e5e`。APK梱包時にも照合する。

起動以外の画面、ヘッダー、下部ナビ、フォント、エンブレム、透過アイコン、2×1ウィジェット、設定・通知・保存・監視・判定の実装を据え置いた。旧プロトタイプ01〜04と処理工程インジケーターの採用原本は添付・確認範囲に見つからず、原本との照合は未完了。署名鍵、applicationId、versionCode、データ領域に変更なし。旧実機への更新に必要な一致署名鍵は引き続き未確認。

実装コミット `1e783b59d018a7f6f77dd81d8fe45ced0730251f`。Chromiumの480×854・854×480で登場、完成、終了の順序・描画差分・外部通信なしを確認。Android単体285件、JPX財務エビデンス回帰12件、米国回帰CI 47536997851、AndroidプレビューCI 47536997847が成功。初回ブランドCIのAPI28は横画面撮影後の再起動でエミュレーターに color buffer 異常が出て縦画面の段階待ちが失敗。通知CIのAPI35は初回通信画面の試験中にエミュレーターが切断された。起動と通信画面の試験を分離し、画像テストの回転処理・失敗ログとエミュレーターGPU設定を修正して再検証する。

[署名付きBuild 30](https://github.com/osawamas/value-hunter-ai/actions/runs/47536997875/artifacts/15939871753) の保存期限は2026-12-13 00:35 JST。ソース実装は上記 `1e783b59`、テスト用マージSHAは `f6f782b1ea7e54574f7c9665ebca52987889c95a`。APKを取得してSHA-256 `049766b151de89e88e34dd2dd03661ed0b5a65ed5d5ffdea3e57b3bafd6414a1` と梱包記録の一致、署名証明書 `1b635de7ac24047c0b6ba148532fb1d6630d370392fbb6f22660a9c2d37cbf56`、パッケージ `jp.valuehunter.privatewatch.diagnostic19`、versionCode 30、minSDK26を確認した。前回配布候補の証明書とは不一致。既存アプリを保持したまま、一致する署名鍵で更新する手順は前項を参照。

API35のソフトウェア描画で起動フォールバックが起きたため、`a9c13394225d3ca4f1a91729835ddad5b72e1ca9` でCanvasにCPU優先ヒントを追加。描画関数、絵、速度、941×1672の描画面は維持した。初期読込と最初の演出フレーム以降の描画監視は各12秒の前景時間で管理し、異常時は理由をログに記録する。現在の同梱HTML SHA-256は `5e4a96f3881e1a68b169d946d26d6b17c116ac6d963799f68cb59f74532e366c`。Chromiumの縦横再検証、単体285件、計装コンパイル、APK組立・梱包照合が成功。

[最新の署名付きBuild 30](https://github.com/osawamas/value-hunter-ai/actions/runs/47538039053/artifacts/15939837778)（旧候補を置換）の保存期限は2026-12-13 00:46 JST。APK取得後に署名と梱包時のSHA-256 `8924c00aa31346588a8581d680586663acff41a9b981d8a7eb044ca5fb83b831` を照合した。署名証明書 `11ffd79c83af831a2bbb065dd722f098a90b55ea8c8d0d49d675c7b6a01f9b8c`。ソースは上記 `a9c13394`、versionCode 30、minSDK26、targetSDK34。旧版署名とは異なり、一致する鍵を確保した旧端末での更新とデータ保持は未確認。旧版の削除や署名鍵の交換は行っていない。

[通知回帰 47537588531](https://github.com/osawamas/value-hunter-ai/actions/runs/47537588531) はAPI28・34・35で成功。日米の無音配信・点灯・通信設定・再起動・履歴・重複抑止と参考通知の既存検証を維持。API34・35ではWebView描画プロセスを終了させ、旧画像からホームへ復帰する確認を追加した。通知CIのソースは `6c5cd65a`。以降の製品差分はスプラッシュの描画ヒントとタイムアウト診断で、通知処理は同じ。

現物機種でのバックグラウンド・戻る操作・定期監視、署名互換更新、端末データ保持は未確認。市場データは12月3日保存値の日本株2,894/3,689（78.45%）、米国株正式2,241/5,075（44.16%）、米国一次4,795/5,075（94.48%）を基準とする。90%正式判定の達成は未確認。PR更新で起動した[市場CI 47536997818](https://github.com/osawamas/value-hunter-ai/actions/runs/47536997818)の正式集計は作業時点で未確定。SGXは対象外で、自動起動した既存SGXジョブの失敗は修正対象外。追加費用0円、main未統合。

[最終ブランドUI CI 47538446724](https://github.com/osawamas/value-hunter-ai/actions/runs/47538446724) はAPI28・35で成功。API35の横画面テストは設定値の直接変更で回転していなかったため、`9d530728` でWindowManagerの回転制御を使うよう修正した。実アプリの変更はない。両APIで縦横それぞれの登場・完成・ホームを取得し、横640×320の画像上で黄金エンブレム、タイトル、地球およびホームのヘッダー・固定ナビを確認。撮影は [API28](https://github.com/osawamas/value-hunter-ai/actions/runs/47538446724/artifacts/15940910707) と [API35](https://github.com/osawamas/value-hunter-ai/actions/runs/47538446724/artifacts/15940850382) に保存。実機のフレームレートは未測定。開発状態は署名付き機能候補を確保し、旧版からの安全な更新と実機確認を待つ。

### 署名履歴確認と米国財務の照合補完

過去のAPKワークフローとAndroidのGradle設定を確認した。直近の配布は `assembleDebug` で生成し、`apksigner verify` で検証する構成。署名用キーストアの復元、署名Secrets参照、固定署名設定は確認できなかった。署名と無関係の市場データSecretsは別ジョブにある。リポジトリのSecrets一覧APIは接続権限不足（HTTP 403）であり、未使用のSecretsの有無は未確認。確認した配布APKの署名証明書は実際に異なる。利用者が保持するのはGitHub Actions配布APKで、旧署名鍵の所在は不明。このAPKから署名用秘密鍵は復元できない。既存アプリは削除・初期化しない。旧APKに一致する鍵が別途発見されれば上書き用APKを作成できる。

`android-private/tools/sign_compatible_apk.sh` に署名だけを確認する `--check` と、対象端末から現在のAPKを一時コピーして照合する `--device SERIAL` を追加した。端末にインストールやデータ書込は行わない。ローカルでの例は `bash android-private/tools/sign_compatible_apk.sh --device SERIAL --check candidate.apk`。旧鍵が見つかった場合は `--check` を外し、末尾にキーストアのパス・エイリアス・出力先を渡す。配布APK2個で署名違いを検出し、同一署名、検証用ADB、既存ローカル鍵の再署名と証明書一致を確認。旧端末のデータ引継ぎは未検証。将来の新規配布では、配布に用いる同一鍵を利用者の管理下に保存して更新時も継続使用する必要がある。

米国では既存の柔軟判定へ、SECのドル建て20-F/40-Fの米国会計基準・IFRSによる財務の取得経路を接続した。IFRSは親会社所有者帰属の純資産を使い、非支配持分を含む総純資産は使わない。同一提出書類の表紙株数を優先し、米国会計基準では表紙株数がない場合に限り、同一提出書類・同じ決算日の発行済普通株数を利用する。表紙株数の矛盾、異通貨、異提出書類、株式分割、優先株の保留を維持。優先売上タグが古い場合は、同じ基準の有効な代替タグを探す。既定のキャッシュ更新時に適用し、全件の強制再取得は行わない。既存の判定閾値とUI・スプラッシュは変更なし。米国の実銘柄での追加正式判定数は未計測。

保存済み12月3日データの再確認では、日本株の未判定795銘柄は財務根拠不足439・株式異動未確認329・終値欠落27だった。通期訂正版iXBRL欠落159件は、訂正前の数値をそのまま正式判定に戻さない。米国株の未判定2,834銘柄の主な記録は非正財務904、親会社純資産欠落410、財務または識別不足406、株数基準欠落279。保存基準は日本株の正式78.45%、米国株の正式44.16%・一次94.48%。進行中の市場CI 47536997818は今回の米国補完変更より前のソース。出典 https://github.com/osawamas/value-hunter-ai/actions/runs/47348379036/artifacts/15851286310 。

ローカルのAndroid単体287件・APK組立、米国の保存データ再生回帰4件が成功。実機の既存データと同一署名での更新検証、最新市場の判定率と90%到達は未完了。追加費用0円、main未統合。

### 公式株式異動の差分再照合と米国財務経路の同条件比較

市場CI 47536997818 は完了。2026-12-03の日本株は2,894/3,689（78.45%、厳格2,710、柔軟184、三段階821/4/0）。未判定795は財務439、株式異動329、終値27。米国株は検証済み保存一覧の同日リプレイで2,242/5,075（44.18%、厳格1,460・柔軟782・三段階162/52/7）。未判定2,833の主因は非正財務904、親会社純資産413、財務または識別403、評価根拠323、株数欠落279、株式分割159。米国12月4日は日付一致する一覧を確認できなかった。上記の米国実測はa0ce673eの財務補完が入る前。https://github.com/osawamas/value-hunter-ai/actions/runs/47536997818/artifacts/15940707700

日本株の株式異動保留は、対象企業に期末後の公式比率が追加・更新されたときだけ既存の訂正・株数照合を優先再実行する。同一の公式比率は実行済みとして保持し、同じデータの連続照合を避ける。429・503のバックオフ、原本PDFと公式比率の一致、日付・財務根拠の条件は維持。保留件数の実測改善、財務439件と終値27件の追加救済は未確認。

米国ライブ再生に同一のSEC原本、株価、株式異動、対象一覧で補完を有効・無効にする比較を追加。正式追加・減少・差分銘柄と入力改善件数を記録する。同じ評価条件で財務取得経路だけを比較し、既存のFSDS補完と区別する。比較向けの手動CIではJPX処理と米国5年株価の再取得を省略できる。Android単体288件、保存データ再生回帰4件成功。署名の調査は保留。UI・通知には変更なし、main未統合、追加費用0円。

保存済みのJPX代替経路ではEDINET年次原本との照合40件、正式判定への入力0件だった。期中の提出を37件確認したが、株数・BPSや株式異動の確認が揃わなかった。次回から、まず保存済みJPX株式異動資料で判定可能性を調べ、根拠が揃う銘柄にEDINET照合枠を使用する。対象ゼロの場合は情報源の健全性確認を最大5件に絞る。期中の会計値を無条件に年度情報に混ぜない。Pythonの照合回帰4件成功。

米国の初回比較CI 47540468946 は照合済み上場一覧ペアを確保できず実測なし。過去の対象限定再生で照合実績のある一覧の保存元 47287010643 を指定して再実行した。

[米国の同条件比較 47540607236](https://github.com/osawamas/value-hunter-ai/actions/runs/47540607236/artifacts/15941705908) 完了。2026-12-03の照合済み5,075銘柄、終値5,070、SEC処理対象4,667件を完走。5年株価履歴を再取得せず、両群の財務取得経路だけを変更した。正式判定は2,070→2,078（40.79%→40.95%、純増8）。財務入力が変わった591件のうち、正式判定追加9、減少1、変更後も未判定331。追加はACRS・AUR・CTNT・FRO・HOLO・KRSA・PSFE・QTEX・TXG、減少はSMTC。SMTCは変更後、PSRと営業CF倍率がともに高いが、同業比較で高値方向の裏付けが揃わず暫定に保留された。この比較の前後は同一条件であり、履歴を含む別計測44.18%と直接比較しない。変更後の未判定2,997、主因は非正財務1,071、親会社純資産欠落413、財務・企業識別403、評価根拠不足320、株数基準欠落279、株式分割159。

日本株の同日銘柄監査では、株式異動保留329件のうち200件が営業財務あり、129件が営業財務なし。終値欠落は1758、1764、1787、1788、3045、3184、3426、3944、4365、5025、5644、5922、6346、6396、6558、7058、7067、7345、7515、7681、7863、9087、9361、9362、9476、9849、9976。取得制限によりJPX日報・マスターのクラウド端末での再取得はHTTP 403。保存済みの銘柄監査を再利用し、欠落を前日終値で補完していない。次回は営業財務あり200件に紐づく公式株式異動資料を優先する。https://github.com/osawamas/value-hunter-ai/actions/runs/47536997818/artifacts/15940707700

### 同一決算の営業CF・売上による米国赤字企業の評価

40.95%の比較結果で非正財務の未判定1,071件を集計。旧営業財務の組が欠損859件、うち独立財務に株数付き営業CFと売上がある528件。既存の業種・財務リスク診断で明示の阻害要因がないものは311件で、これは同一書類・期間・株数や利回りを照合する前の調査上限。追加数の見込みとして採用しない。

既存の厳格・同業・回復判定後に、同一提出書類・当期と前期の期間・株数が一致する営業CF、FCF、売上と健全な貸借を利用。確認済みのリスク、反対指標、優先株、株式分割を引き続き除外する。割安は第一段階まで。営業CFの小幅な減少を許容する経路では、既存の検証済み株価履歴、低PSR、営業CF利回り、正のFCF利回りをすべて要求する。売上とキャッシュの倍率が高く伸びが限定的な場合に限り、割安非該当を判断する。年度の開始日と前期も照合するため、旧キャッシュは通常の財務更新で再取得された後に適用し、全件を強制再取得しない。

Android単体289件、純Java再生コンパイル成功。日本株は同じ保留銘柄の模擬資料で、新比率の再照合なしでは保留、原本と一致した比率の到着後に保留1→0となる回帰を追加した。不一致資料は保留を維持。日本の市場全体の改善は別途測定が必要。米国は照合済み12月3日一覧を再利用し、5年株価を再取得せず財務経路の有効・無効を同じ入力で比較する。UI・スプラッシュ・通知の実装は変更なし。費用0円。

[同条件の市場比較 47541887396](https://github.com/osawamas/value-hunter-ai/actions/runs/47541887396/artifacts/15942506012) は完走。12月3日の同一5,075銘柄・終値5,070・SEC処理4,667で、今回の営業財務ルート無効2,078、有効2,078（40.95%）、追加0・減少0。前回の財務取得拡張の純増8は同時に再現した。5年株価を含む統合モードにおける今回の差分は未実測。保存済みの履歴あり別計測では対象群のうち883件で価格履歴比率を確認でき、71件で価格回復の障害がなかったが、財務取得時点も異なるため履歴の因果効果とは扱わない。

実測後に保存済みの倍率と既知リスクを照合すると、当期・前期の原本条件を確認する前でも、今回の割安方向の基準に入るのは12件、非該当方向5件、履歴補強方向9件（重複あり）だった。311件の調査上限の大部分は価格・CFの根拠で絞られる。同じ倍率を細かく動かす再計測を繰り返さず、今後は保存済みの履歴と原本を使える銘柄から、既存の複合評価を比較する。日本株は模擬資料以外での今回の改善効果未測定、直近確認値2,894/3,689（78.45%）。main未統合、追加費用0円。

### 財務判定・複合評価・簡易監視の分離

日米の既存診断出力に厳格財務・正式の柔軟経路・簡易監視を含む合計を追加。正式の柔軟経路には既存の部分財務・複合の根拠で正式認定された銘柄のみを含む。参考・推定評価は既存の経路、根拠、信頼度と分けて保持し、正式件数に混ぜない。日本の簡易監視は両日の午後終値かつ確認済みの権利異動除外、米国は取引日と終値値が一致しショック判定の検証を通過した履歴を使う。急落条件に入らない銘柄も「監視できた」と数える。正式・簡易を銘柄単位で重複排除する。急落のみの銘柄を割安と判断せず、三段階は従来の正式スコアを利用する。USの推定割安は従来の参考通知条件と経路表示を維持。UI、通知送信、スプラッシュに変更なし。

保存済み2026-12-03の全範囲の成果物 https://github.com/osawamas/value-hunter-ai/actions/runs/47536997818/artifacts/15940707700 を再集計。JPXの厳格財務2,710、正式柔軟184、正式合計2,894/3,689（78.45%）。検証済み簡易監視3,558/3,689（96.45%）。USの厳格財務1,460、正式柔軟782、正式合計2,242/5,075（44.18%）。検証済み簡易監視5,062/5,075（99.74%）。USの参考割安140の内訳は財務134、財務と他の根拠の複合1、価格による参考5。参考評価の通知適格は20。保管済み成果物は簡易監視全銘柄と正式全銘柄の交差を含まないため、重複除外後の評価可能率は下限と上限を併記（JPX 96.45〜99.27%、US 99.74〜99.90%）。簡易監視率を正式割安判定率に加算しない。再現は `python android-private/tools/replay_evaluation_coverage.py 保存済みZIP`。新実装は当日の完全な入力で重複を除いた正確な件数を出力する。新規の全市場取得は行っていない。

検証はAndroid単体291件、保存成果物の再集計。米国では非急落の検証済み履歴が簡易監視にのみ加算されること、日本では午後終値欠落・不明な株式異動・異動除外・曖昧な終値を簡易監視へ加えないことを確認。今後は新しい日付での正確な重複除外後の集計と、既存の複合評価による候補・通知の到達を測る。財務取得経路の追加、倍率の変更、APKの再生成、署名調査は保留。main未統合、追加費用0円。

### 簡易監視から複合評価・正式通知までの確認

既存複合評価が独立根拠と既存閾値で上位段階を確定した場合、先行した相対評価による第一段階で評価を打ち切らないようにした。既存の非該当を昇格させず、急落・価格履歴のみで正式判定を作らない。通知設定、重複制御、無音チャンネル、UI、スプラッシュはそのまま。米国の専用計装では模擬の1銘柄について単独の価格履歴、財務の追加、正式三段階、Android受信・履歴・再実行時の重複抑止を検査する。実市場からの通知件数と区別する。

日本株の市場CIには正式判定の銘柄コードと簡易監視可能コードを両方保存するようにした。過去ZIPはコード配列がないため既報の上下限を維持。以後のZIPでは同一日の和集合を計算可能。米国は新診断の重複除外済み件数を利用し、正式・参考候補の評価件数と監視件数を区別する。大規模な再取得は行っていない。旧署名は保留。追加費用0円。

実装 `c85681bb`。Android単体291件、計装コンパイル、JPX午後終値のPython回帰が成功。[専用Android CI 47543403690](https://github.com/osawamas/value-hunter-ai/actions/runs/47543403690) のAPI35で `COMPOSITE_MONITORING=1 EVALUATED=1 FORMAL=1 ANDROID_DELIVERED=3 HISTORY=3` を確認。模擬銘柄1件で財務根拠が加わる前は通知0、複合評価で割安・かなり割安・超割安の各段階がAndroidに到達し、履歴3件、同一段階の再処理は通知0。米国側の模擬結果であり、日本株・実市場の通知到達数は未測定。

旧成果物を使った監視範囲は日本株96.45〜99.27%、米国株99.74〜99.90%。正式判定は日本78.45%、米国44.18%。旧成果物で分かる米国の正式または参考候補の評価数は2,242＋140＝2,382/5,075（46.94%）。日本の同じ指標は参考候補の銘柄全件が揃わないため未確定。両市場の実市場での正確な監視和集合は、新しい監査出力が生成される次の定例取得時に確認する。署名保留、追加費用0円、main未統合。

### 第一弾の回復基準と初回実機テスト

開発再開時の確認済み基準は `122613bcc0adf367997d7ca2b9e64b8d9fcce355`。基準ビルドは [CI 47608106929](https://github.com/osawamas/value-hunter-ai/actions/runs/47608106929)。同時に、既存データを残して実機確認できる独立パッケージ `jp.valuehunter.privatewatch.fieldtest1` を任意ビルドとして追加。標準ビルドは従来の `jp.valuehunter.privatewatch.diagnostic19`。UI、アプリ表示名、ブランド画像、監視、評価、通知のソースは同じ。独立版は初回用の新規データ領域を使い、既存版のデータと権限はそのまま残る。旧版の上書き・アンインストール・初期化、旧版データの移行は行わない。新しいCI実行のデバッグ署名は固定されていないため、同じ独立版を後から更新する場合も署名照合が必要。

実機確認は Huawei MediaPad M5 lite（Android 9）と OUKITEL WP100 Titan。縦横で起動演出の途中・完成、ホーム、処理工程インジケーター、通知一覧を撮影し、フォント・余白・下部固定メニューとともに採用資料と照合する。ランチャーの透過アイコンと2×1ウィジェットも撮影する。過去のUIプロトタイプ01〜04とインジケーターの承認原本は確認できていない。差分があれば承認資料を確認してから修正する。通知の検証時は旧版を削除せず、必要に応じて旧版の通知を一時停止して2つのアプリからの通知を混同しない。日米監視、初回取得と財務更新、三段階の無音・点灯・履歴・重複、通信停止・復帰、再起動、バックグラウンドと負荷をまとめて確認する。実機のUI承認を完了条件とする。

判定内容の差分はなく、今回は新しい市場の全件測定を行っていない。12月3日保存基準は日本正式78.45%、米国正式44.18%、米国の正式または参考46.94%、簡易監視を含む範囲は日本96.45〜99.27%、米国99.74〜99.90%。API35の米国模擬三段階通知・履歴各3件の既存検証を再利用する。追加費用0円、main未統合。

初回実機テストへ渡すAPKは [独立版 Build 30](https://github.com/osawamas/value-hunter-ai/actions/runs/47608230748/artifacts/15970211906)。ソース `ba36e635a0c7884da238209352ed61fedee8511c`、SHA-256 `58b760c44c140f2630ba5567abf9cc6ee8d24ff9a0545f6980a6086366089e2f`、証明書SHA-256 `904adc0c9199fc7dee35ee5389fc94884dd6d11c0909b52990df909fd526869b`、保存期限は2026-12-13 13:27 JST。ZIPを取得してAPKの署名、整合性、versionCode 30、minSDK26、別パッケージを確認。基準と独立版の同梱アセット121項目はすべてバイト一致。両ビルドCIでAndroid単体291件、APK組立、ブランド・署名検査に成功。対象実機でのインストールおよびUI・機能は未検証。

回復用の [基準APK](https://github.com/osawamas/value-hunter-ai/actions/runs/47608106929/artifacts/15970076940) は `122613bc`、SHA-256 `9e10306c8ca2eb56ffd0264cfae52d5ce1d58c44b44623bf755bfa0a84a8d6d6`、保存期限2026-12-13 13:26 JST。過去に同じパッケージ名のCI版をインストール済みの場合は署名確認が必要。初回の実機テストには独立版を用いる。使用量は環境から直接確認できないため、次の工程はユーザー報告の最新残量と実機確認結果に基づいて決定する。

### 2026年12月8日 正式黄金エンブレムとUIの復元

分割素材37件のSHA-256一致を確認し、`8ec0e928` でエンブレム、ネイビー・ゴールドのテーマ、ホームの実状態表示、4項目ウィザード、サイネージを実装した。[画面ごとの復元状況と検証記録](design/ui-restore-20261208.md) を参照。旧端末データ保護のため、初回確認用は独立パッケージ `fieldtest2` を使用する。

### 2026年12月8日 Prototype 04 の直接移植

実装 `009a0ba4`、配布候補 `012fc38d`。正式HTMLの画面、CSS、SVGをローカルWebViewに接続。[4寸法の原本比較、実装一覧、APK、署名と未反映項目](design/prototype04-android.md) を保存した。既存fieldtest2の署名鍵は確認できなかったため、配布候補はデータ領域が独立したfieldtest3。
