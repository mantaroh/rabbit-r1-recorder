# R1 の hermes クライアントを本番ゲートウェイにつなぐ（設計）

2026-12-08 JST

## 結論

クライアント側は、思っていたより揃っています。
`Settings.kt` に 5 項目（キー名も含めて）があり、REST・WS の両方に CF-Access ヘッダーが付き、
`profile` も transcribe / `session.create` / `session.resume` に入っています。
写真は attach → submit の順で直列、空の transcript も無音として扱われています。

足りないのは次の 6 点です。今回はここだけ直します。

| # | 足りないもの | 今の挙動 | 直し方 |
| --- | --- | --- | --- |
| 1 | 値を端末に入れる手段 | 240×320dp の設定画面に手入力するしかない | `run-as` 経由で JSON を流し込み、起動時に取り込んで削除 |
| 2 | 設定画面が秘密値を持っている | マスク付き EditText に現在値を読み込んでいる | ホスト名と「設定済み／未設定」だけを出す。入力欄は空のまま |
| 3 | 接続失敗の区別 | WS アップグレードの 401・400・530 やネットワーク不通は OkHttp の例外文がそのまま出る。403 も再試行し続ける | 失敗の分類を 1 か所にまとめ、REST・WS・文字起こしで共通に使う |
| 4 | 再接続で表示が二重になる | 再接続ごとに `messages` を全部 replay している | 2 回目以降は replay しない。`inflight` は続きのストリームとして開く |
| 5 | 機内モードからの復帰が遅い | 指数バックオフで最大 30 秒待つ | ネットワーク復帰を検知したら即再接続 |
| 6 | REST の資格情報が揃っていない | `/api/health` にセッショントークンを付けていない | 全 REST で同じヘッダー付与関数を通す |

## 投入手段: `run-as` で JSON を流し込む（案 b の変形）

```
ssh <サーバー> 'cat ~/.hermes/…'  →  手元で JSON を組み立てる（ファイルに書かない、パイプのみ）
  → adb shell "run-as com.r1.audioprobe sh -c 'cat > files/hermes-import.json'"   ← 標準入力で渡す
  → アプリ起動時に Settings が取り込み → ファイル削除 → ログには「imported 4 keys」だけ
```

| 案 | 秘密値が残る場所 | 判断 |
| --- | --- | --- |
| a. launch extras（`--es hermes_secret …`） | 手元のシェル履歴、端末の `am` のコマンドライン | 不採用。既存の方式には一番近いが、秘密値がコマンドラインに乗る。さらに exported な Activity から `baseUrl` を書き換えられると、次の接続で秘密値を別ホストへ送ってしまう |
| b. `adb push` で /sdcard に置く | 共有ストレージ（他アプリから読める） | 不採用 |
| **b'. `run-as` の標準入力で app-private に置く** | どこにも残らない（取り込み後に削除） | **採用**。`run-as` は debug ビルドで使えて、`shared_prefs` の確認で既に使っている手順 |
| c. 既存の設定画面 | — | 入力が現実的でない。編集用には残す |

> ⚠️ **重要:** `run-as` は debuggable なビルドでしか使えません。
> 今 R1 に入っているのは `assembleDebug` の APK なので問題ありませんが、release ビルドに切り替えたらこの手段は使えなくなります。

取り込むファイルの形式（キーは既存の SharedPreferences と同じ名前）:

```json
{ "base_url": "https://…", "access_client_id": "…", "access_client_secret": "…",
  "session_token": "…", "profile": "r1" }
```

- **書く場所**: `Settings` の初期化時（hermes 単体と audioprobe の両方で効く）
- **部分更新**: 入っているキーだけ上書き。`profile` が無ければ既定の `r1`
- **失敗時**: JSON が壊れていたらファイルを `hermes-import.rejected` に改名し、値は一切ログに出さない

## 接続失敗の表示

`Failure.kt`（新規）に分類をまとめます。表示は既存 UI に合わせて英語です。

| 原因 | 判定 | 表示 | 再試行 |
| --- | --- | --- | --- |
| Access 拒否 | HTTP 403（アップグレード含む） | `403 Access: service token rejected` | しない |
| Access がログイン画面へ | HTTP 302 | `302 Access: policy must be Service Auth` | しない |
| セッショントークン不正 | HTTP 401 / WS 4401 | `401 Hermes: session token rejected` | しない |
| Host ヘッダー | HTTP 400 で detail に Host | `400 Host header rejected (tunnel)` | しない |
| Origin/Host ガード | WS 4403 | `4403 origin/host guard` | しない |
| トンネル切断 | HTTP 530 / 1033 | `530 tunnel down` | する |
| オリジン停止 | HTTP 502 | `502 hermes serve not running` | する |
| ネットワーク不通 | `UnknownHostException` / `ConnectException` / `SocketTimeoutException` / ネットワーク無し | `offline: <種類>` | する（復帰を検知したら即） |

チャット画面では、`FAILED` だけでなく `RECONNECTING` の原因も 1 行出します（同じ原因が続く間は繰り返さない）。

## 再接続と `session.resume`

```
WS open → gateway.ready → (初回) session.create
                          (2回目以降) session.activate → 失敗なら session.resume(profile=r1, omit_messages=true)
          → inflight があれば、その本文でストリームを開き直し、以後の message.delta を続けて表示
```

> ⚠️ **重要:** 依頼文は「再接続のたびに session.resume」ですが、今のコードは **activate を先に試し、失敗したら resume** にしています。
> コメントによると、まだ state.db に書かれていない生きたセッションは activate にしか応えないためです。
> この順序は残したいと考えています（resume への置き換えはしない）。

`inflight` の中身（今のコードは `assistant` キーを読んでいる）は、実装前にサーバー側のソースを読んで確かめます。
食い違えば PROTOCOL.md に書きます。

## 変更するファイル

| ファイル | 変更 |
| --- | --- |
| `hermes/…/Settings.kt` | JSON 取り込み、`applyAuth(Request.Builder)`、WS URL に `&profile=` を追加、`mask()` |
| `hermes/…/Failure.kt`（新規） | 失敗の分類と表示文言 |
| `hermes/…/HermesClient.kt` | 分類の利用、致命的エラーで再試行しない、`NetworkCallback` で即再接続、ログのマスク |
| `hermes/…/HermesHttp.kt` / `Transcriber.kt` | `applyAuth` と `Failure` を使う |
| `hermes/…/ChatActivity.kt` | 再接続時の replay 抑止、inflight の続き表示、RECONNECTING の原因表示 |
| `hermes/…/MainActivity.kt` | 秘密値を読み込まない。ホスト名と各項目の「set / not set」、最後の接続結果を表示 |
| `hermes/PROTOCOL.md` | 実測との差分（WS アップグレード失敗時のステータス、inflight の形など） |
| `audioprobe/…/HermesStatus.kt` | `applyAuth` に寄せる（挙動は同じ） |
| `README.md` | 投入手順（コマンドの形だけ。値は書かない） |

影響範囲は hermes のソースセットを共有する 2 アプリ（`com.r1.hermes` と `com.r1.audioprobe`）です。
lifelog 側の `UploadSettings` や Worker には触りません。

## 検証（実機 R1）

| 項目 | 方法 | 証跡 |
| --- | --- | --- |
| 接続 | 起動 → `gateway.ready` → `session.create` | logcat の `R1Hermes` 行、画面のスクショ |
| チャット 1 往復 | 短い文を送ってストリーミング表示を見る | スクショ 2 枚（途中・完了） |
| PTT | 短い発話 → 文字起こし → 返答 | スクショ。発話は手元でお願いすることになります |
| 403 | Secret だけ壊した JSON を取り込む | 画面の表示 |
| 401 | トークンだけ壊した JSON を取り込む | 画面の表示 |
| 機内モード復帰 | `cmd connectivity airplane-mode enable/disable` | logcat の再接続〜activate/resume 行 |

> ⚠️ **重要:** APK を入れ替えると録音が止まります。
> 検証の後に `am start … --ez autostart true` で必ず録音を戻します。

> ⚠️ **重要:** PTT の発話は私からは出せません。
> スピーカーから音を流す方法もありますが、確実ではないので「未確認」になる可能性があります。

## 承認が必要な操作

| 操作 | 理由 |
| --- | --- |
| サーバーへの ssh で 2 ファイルを読む | 秘密値の取得。値は画面にもファイルにも出さずパイプで端末へ |
| `./gradlew.bat :audioprobe:assembleDebug`（と `:hermes`） | 数分・数 GB のメモリ |
| R1 への `adb install` と機内モード切り替え | 録音が一時停止する |

## 実装中に分かったこと（設計からの差分）

| 項目 | 内容 |
| --- | --- |
| WS のトークン不正 | Hermes は 4401 で切断せず、**アップグレードを HTTP 403 で拒否**する（空の text/plain）。Access の 403 と見分けがつかないので、403 のときは同じ資格情報で `/api/sessions` を 1 回叩き、403 なら Access、401 ならトークンと判定する |
| Access が効いていない | 資格情報なしでも Hermes まで届き 401 が返る（サーバー自身からも、自宅 PC からも）。Access アプリの対象範囲か Bypass ルールの問題。サーバー側の設定なので今回は触らない |
| r1 プロファイルの STT | `profile=r1` は効いていて openai が選ばれるが、`~/.hermes/profiles/r1/.env` にも `~/.hermes/.env` にも OpenAI のキーが無く、400 になる |
| ストリームのずれ | ストリーム中に別の行（再接続の通知）が足されると、末尾の位置計算がずれて文字がはみ出していた。終端位置を変数で持つように直した |
| 再接続の二重起動 | ネットワーク復帰の通知が続けて 2 回来るので、接続を試している最中は無視する |
| `HermesStatus.kt` | `HttpURLConnection` なので `applyAuth()` に寄せず、そのまま |
| サーバーのホスト | ソースは `giraffe` の `~/.hermes/hermes-agent` @ `a6d60eda2a` で確認した |

## 検証結果（実機 R1、2026-12-08 JST）

| 項目 | 結果 | 証跡 |
| --- | --- | --- |
| 取り込み | OK | `imported settings: base_url, access_client_id, access_client_secret, session_token, profile`。取り込み後にファイルが消えていることも確認 |
| 接続 | OK | `ws open (101)` → `gateway.ready` → `session.create ok — session 47848591… running=false inflight=none messages=0` |
| チャット 1 往復 | OK | 送信後 `thinking` → 返答が流れて `idle · ctx 2%` に戻る（スクショ） |
| 機内モード（切断中に返答が完了） | OK | `network available — reconnecting now` → `session.activate ok … running=false inflight=none messages=4`。完了した返答を履歴から補って表示 |
| 機内モード（返答の途中で復帰） | OK | `session.activate ok … running=true inflight=streaming=true chars=3935`。完了時に `stream differed from final reply (7100 vs 7127 chars) — replaced` となり、最終表示は全文で正しい |
| 401 表示 | OK | `ws down — 401 Hermes: session token rejected`。再試行しない |
| 403 表示 | **未確認** | Access が資格情報を確認していないため、Secret を壊しても `session.create ok` になる |
| 設定画面 | OK | host / profile / access set / token set / status だけを表示し、資格情報の欄は空 |
| 接続テスト | OK | `hermes 0.23.6` → `gateway.ready` → `session.active_list: 0 live session(s)` |
| PTT | **未確認** | サーバーが `400 stt is configured to use openai … OPENAI_API_KEY is not set` を返す。クライアントは r1 プロファイルまで届いている |
| 写真添付 | **未確認** | コードは変えていない（attach → submit の直列は既存のまま） |

> ⚠️ **重要:** 再接続をまたいだストリームは、表示中に少し欠けることがあります（今回は 27 文字）。
> `message.complete` で全文に置き換わるので、最後には正しくなります。

## ターン数

| 予定 | 実際 |
| --- | --- |
| 設計 2 / 実装・検証 4 | 設計 2 / 実装・検証 2（JDK 17 の再インストールと R1 の接続待ちを含む） |
