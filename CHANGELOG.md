# 変更履歴 (CHANGELOG)

バージョンごとの変更点を記録します。

## v0.5.2 (2026-12-09) — 非VR時にマネキンを消す（ヒステリシス付き）

ヘッドセットを外している間はマネキンを消す仕様を実装した（2026-12-09 本人決定）。Vivecraft はヘッドセットを外すと自動でデスクトップモードへ落ち、VSE の `head.pos` メタデータが消えるため、それを非VRの検出に使う。狙いは2つ: 統合版に「席を外した人の人形」が残らないことと、不要なマネキンの処理を減らすこと。

- 追加: config `mannequin-hide-when-not-vr`（デフォルト true）。true の間、非VR状態が続いたらマネキンを削除し、本人の通常表示を復帰させる（従来の restoreVisibility 経路）。false にすると v0.5.1 までと同じく、非VRになった瞬間に即時削除する
- 追加: config `mannequin-hide-delay-ticks`（デフォルト 60 tick = 3秒）。削除までの猶予（ヒステリシス）。近接センサーのチャタリング等で一瞬だけ VR 判定が外れても、消えたり出たりを繰り返さない。猶予の間、マネキンはポーズ更新が止まってその場で静止し、VR に復帰すればカウンタはリセットされる。0 で即時削除
- 修正: マネキンの（再）生成時に装備ミラーのスナップショットを破棄し、その tick のミラーリングで全装備を強制適用するようにした。スナップショットが残っていると「変化なし」と判定され、再生成されたマネキンが無装備のままになる事故への対策（特に、マネキンが死んだ場合の再生成経路）
- 変更なし: デモモードの挙動（デモモード中は従来どおり非VRでもマネキンを残す）
- `/vivebridge status` の表示に非VR時マネキン非表示の状態（ON の場合は遅延 tick 数）を追加

### デプロイ (2026-12-09, alternapc 本番サーバー / Paper 26.3 + Geyser 2.12.1-b1325)

- プラグイン v0.5.2（jar 17,169 bytes、SHA256 3be6ca4f45792a4ada79c5ce6aa62db94e3b718e1eb5c5e5a1cd07dfb6527bd2）を配置し再起動1回。旧 jar は `F:\mc-server\plugins\VivecraftBedrockBridge.jar.bak-0.5.1` へ退避。本番 config へ `mannequin-hide-when-not-vr: true` / `mannequin-hide-delay-ticks: 60` を追記
- 起動ログで v0.5.2 のクリーンな有効化、拡張の定義 `vivecraftbedrockbridge:vr_avatar` と 29 プロパティ登録の維持、エラーなしを確認。`/vivebridge status` でも「非VR時マネキン非表示: ON (60 tick)」を確認済み
- 目視確認は本人の次回接続時（要 `demo-mode: false`）: ヘッドセットを外して約3秒でマネキンが消えるか、被り直すとマネキンが装備付きで戻るか

## v0.5.1 + パック [0,1,4] (2026-12-09) — 頭フォールバックのゲート化、腕のねじれ除去、防具アタッチャブルの有効化

パック [0,1,3] の実地検証（本人の目視）で判明した3件への対処。手持ちアイテムは描画 OK、防具は一式着ても何も描画されず、兜が空だと頭がスティーブ化し、腕を上げると手元のアイテムだけがひねれる、という結果だった。

### プラグイン v0.5.1

- 追加: config `mannequin-player-head-fallback`（デフォルト false）。false の間、本人の兜が空ならマネキンの兜スロットは空のままになる。v0.5.0 までは兜が空の間は本人のプレイヤーヘッドを被せていたが、統合版ではそのプレイヤーヘッドが素のスキンではなくスティーブの頭として描画される（本人目視で確認）ため、デフォルトで無効化した。true にすると従来挙動に戻る（Java 側マネキンは通常非表示のため、実質統合版向けの修正）。マネキン生成時の初期兜にも同じゲートを適用。`/vivebridge status` の表示にフォールバック状態を追加
- 修正: 腕ポーズのねじれ（twist）除去。調査の結果、Java の ModelPart（`translateAndRotate` は JOML の `Quaternionf.rotationZYX` を使用し、頂点には X→Y→Z の順で適用される）と統合版のアニメーション回転（公式ドキュメントに "euler X-then-Y-then-Z format" と明記）は**同じ合成順序（行列 Rz・Ry・Rx）**であり、順序の不一致は存在しなかった。つまりねじれはプラグイン自身の腕ポーズ表現（`directionToArmPose` が作る (rx, 0, rz)）に内在する、腕の長軸まわりの twist 成分だった。そこで Geyser へ送る前に swing-twist 分解を行い、腕の向きを保ったまま twist だけを取り除いた角度（最短弧 swing のみ）を送るよう変更した。腕の向きは完全に保存される（ランダムな腕ポーズ 2,000 件で数値検証し、方向と行列の誤差は 1e-15 オーダー）。変換は両腕のみで、防具立て自体のポーズ（Java 側表示）と頭・脚は変更していない

### パック [0,1,4]（防具が描画されない問題への仮説検証）

- 原因仮説（根拠あり）: クライアントエンティティ定義に `enable_attachables` が無いことが防具だけ描画されない原因。Microsoft Learn のクライアントエンティティ公式ドキュメントには「enable_attachables: This determines if the entity can equip attachables when this is set to true. This allows the entity to render armor and weapons.」とあり、Bedrock Wiki（entities/entity-intro-rp）も「enable_attachables determines whether or not attachables can be attached to the entity」と説明する。Mojang 公式サンプル（bedrock-samples）の player / zombie / armor_stand の定義はいずれも description に `"enable_attachables": true` を持ち、当方の2定義には無かった。手持ちアイテムはロケータ経由の別機構で描画されるため、この設定が無くても表示されていたことと観察結果（手持ち OK・防具 NG）が一致する。なお [0,1,3] の記録にあった「着用者定義にアタッチャブル関連の指定は要らない」という前提は誤りだった（ゾンビ等の定義にも enable_attachables は含まれている）ため、本エントリで訂正する
- 変更: 両クライアントエンティティ定義（共有定義と RK3 別定義）の description に `"enable_attachables": true` を追加
- 変更: ジオメトリに空の `hat` 骨（head の子、pivot [0, 24, 0]）を追加。バニラ防具ジオメトリ（geometry.humanoid.armor.*）は head / hat / body / rightArm / leftArm / rightLeg / leftLeg の骨へ結合し、当方の骨格には hat だけが無かった。兜のオーバーレイ層が結合先を欠く問題への対処で、上記の主仮説と両立する
- manifest を [0,1,4] へ更新（header / modules の両方）
- 状態: 防具描画は**仮説の実地検証待ち**（本人が統合版へ再接続し、防具一式を着て確認する）。頭フォールバックと腕のねじれも同じ接続で目視確認する

### デプロイ (2026-12-09, alternapc 本番サーバー / Paper 26.3 + Geyser 2.12.1-b1325)

- プラグイン v0.5.1（jar 16,332 bytes）とパック [0,1,4]（5,235 bytes、SHA256 37434d75c1a8fd12e780cbc5382d21665acc1dd9f251ccd70f18117fd62c843b）を配置し、再起動1回で反映。バックアップ: `F:\mc-server\backups\VivecraftBedrockBridge.jar.bak-0.5.0` / `VivecraftBedrockBridge.mcpack.bak-0.1.3`
- 起動ログで v0.5.1 のクリーンな有効化、拡張の定義・29プロパティ登録の維持、エラーなしを確認。本番 config へ `mannequin-player-head-fallback: false` を追記し、`/vivebridge status` でも OFF を確認済み

## パック [0,1,3] (2026-12-09) — 装備・手持ち描画の土台（プラグインのバージョン変更なし）

Stage 2 の装備描画（統合版カスタムエンティティに防具と手持ちを表示する）に向けた、リソースパック側の対応。前提として、v0.5.0 のポーズ追従（腕・頭）は本人が目視確認済み。

- 追加: ジオメトリにアイテム取り付け骨 `rightItem`（forearmRight の子、pivot [-6, 15, 1]、lead_hold ロケータ付き）と `leftItem`（forearmLeft の子、pivot [6, 15, 1]）を追加した。バニラ humanoid ジオメトリと同一の骨名・ピボットで、エンジン標準の手持ち描画はこの骨へアイテムを取り付ける。前腕の子にしたのは、2分割した腕の手の位置にアイテムを追従させるため
- 追加: バニラ名の空エイリアス骨 `rightArm` / `leftArm`（body の子、ピボットは armRight / armLeft と同じ）と `rightLeg` / `leftLeg`（root の子、ピボットは legRight / legLeft と同じ）を追加し、ポーズアニメーションで対応する骨と同じ回転を与えた。バニラ防具アタッチャブルのジオメトリ（geometry.humanoid.armor.*）は head / body / rightArm / leftArm / rightLeg / leftLeg の骨名へ結合するため、既存の head / body と合わせて結合先を揃えるのが目的。防具の腕・脚部分は上腕・大腿の回転まで追従し、前腕・すねの屈曲には追従しない（バニラ防具自体が部位ごとに硬い1パーツのため同等の割り切り）
- 変更なし: クライアントエンティティ定義（両定義とも）。バニラの着用者側（ゾンビ等）は geometry + controller.render.default だけで装備が描画され、着用者定義にアタッチャブル関連の指定は要らない（装備描画はアイテム側アタッチャブルとエンジンが駆動する）。防具アタッチャブル（materials: armor / armor_enchanted、geometry.humanoid.armor.*、controller.render.armor.v2）はバニラパック側に既にあるため同梱しない
- manifest を [0,1,3] へ更新（header / modules の両方）
- 実地検証 (2026-12-09 未明, alternapc 本番サーバー / Paper 26.3 + Geyser 2.12.1-b1325): パック [0,1,3]（5,202 bytes、SHA256 c74880441e2642137b8eb0d1cecb026e5ac92e7ce686d2e27e539715cae5d861）を Geyser の packs フォルダへデプロイし、再起動後の起動ログでプラグイン v0.5.0 のクリーンな有効化、拡張の定義・29プロパティ登録の維持、エラーなしを確認した。統合版で防具・手持ちが実際に描画されるかの目視確認は本人の次回接続時に実施する（VR で剣を持つ／防具を着る → 統合版のスキン姿を見る）

## v0.5.0 (2026-12-09)

Stage 2 のポーズ連動（プロパティ駆動）と装備ミラーリングを実装。

- 追加: Geyser ポーズ連携。プラグインが毎 tick、防具立てに確定したポーズ角度（頭・胴・両腕・両脚、Bukkit の EulerAngle を度数化）を、Geyser 拡張が登録した 29 個の float エンティティプロパティ（`vivecraftbedrockbridge:vb_*`）へ送信するようにした。送信経路はプラグインから Geyser API を直接使う方式（CHANNEL 1）: `GeyserApi.onlineConnections()` → 接続ごとに `entities().byUuid(マネキンの UUID)` で差し替え済みエンティティを引き、`entity.definition().properties()`（公開 API）から識別子で照合してプロパティハンドルを解決・キャッシュし、`updatePropertiesBatched(..., false)` で一括送信する。GeyserApi 自体にはプロパティ参照 API がないため、この定義経由の取得が公開 API での唯一の経路（Geyser-Spigot.jar b1325 の API を javap で確認して確定）
- 追加: リソースパック側のポーズアニメーション。`animations/vr_avatar.animation.json` に `query.property('vivecraftbedrockbridge:vb_*')` で各骨（head / body / armRight / forearmRight / armLeft / forearmLeft / legRight / shinRight / legLeft / shinLeft）を回転させるループアニメーションを追加し、共有定義とプレイヤー別定義の両クライアントエンティティへ `animations` + `scripts.animate` で配線。パックの manifest を [0,1,2] へ更新
- 部位の対応: プラグインが計算する頭（pitch / 相対 yaw / roll=0）・腕（X / Z、Y=0）・脚（X / Z、Y=0、FBT 時のみ）を同名プロパティへそのまま流す。胴は防具立ての BodyPose（現状は常に 0。体の向き自体はエンティティ回転として別途届く）。前腕（vb_rfore_* / vb_lfore_*）とすね（vb_rshin_* / vb_lshin_*）はプラグインが個別角度を計算しないため 0 を送信（関節表現は Stage 3 の領分）
- 追加: 装備ミラーリング。本人の防具（兜・胸当て・脚当て・靴）と両手のアイテムをマネキンへコピーする（毎 tick スナップショット比較し、変化時のみ適用）。兜が空の間は従来どおり本人のプレイヤーヘッドを被せる。防具立ての腕表示は v0.1.0 から有効（`setArms(true)`）なため、手持ち表示に追加変更は不要。これは防具立て自体の見た目（Java 側・未差し替え時）のためのもので、統合版カスタムエンティティ側の装備描画（アタッチャブル）は対象外
- 変更: plugin.yml の softdepend に `Geyser-Spigot` を追加（Geyser API の実行時リンク用）
- 連携の失敗安全: Geyser 連携まわりはすべて例外を捕捉し、失敗しても tick ループや他機能に影響しない（警告ログは最大 600 tick に1回）
- 実地検証 (2026-12-09 未明, alternapc 本番サーバー / Paper 26.3 + Geyser 2.12.1-b1325): プラグイン v0.5.0 とパック [0,1,2] をデプロイし、再起動後の起動ログで v0.5.0 のクリーンな有効化、拡張の定義・29 プロパティ登録の維持、エラーなしを確認。ポーズ送信開始ログ（[pose-link]）と統合版での腕・頭の追従の目視確認は、再起動時点で両クライアントがオフラインだったため次回接続時に実施する

## v0.4.0 (2026-12-08)

Stage 2 のプラグイン⇔Geyser 拡張の連携（ファイルブリッジ）を実装。

- 追加: マネキン（防具立て）のエンティティ UUID 一覧を、Geyser 拡張の `plugins/Geyser-Spigot/extensions/VivecraftBedrockBridge/mannequins.txt` へ自動で書き出すようにした。拡張はスポーンイベントごとにこのファイルを読み直し、一致した防具立てをカスタムエンティティ定義 `vivecraftbedrockbridge:vr_avatar` へ差し替える。これにより、手作業で UUID を登録しなくても、VR プレイヤー本人のマネキンが統合版でそのプレイヤーのスキン姿に描画される
- 書き出しタイミング: マネキンの生成時・削除時（プレイヤー退出時、対象外になった際の片付け時）、プラグイン有効化時（前回の残存エントリを消すため空の一覧で初期化）、無効化時（空の一覧でクリア）
- 書き込みは一時ファイル経由の差し替え方式とし、拡張が書き込み途中のファイルを読まないようにした
- 実地検証 (2026-12-08, alternapc 本番サーバー / Paper 26.3 + Geyser 2.12.1-b1325): S2-0（拡張の定義差し替え: `match=true` + `definition swapped`）と S2-1（リソースパックを Geyser の packs フォルダから配布し、RK3_Vivecraft のスキンが統合版で描画されることを目視確認）が完了

## v0.3.1 (2026-11-24)

ミーナ（Claude）のコードレビュー指摘を受けた修正版。

- 修正: 腕・脚ポーズの計算式が腕の水平付近で破綻する問題。`rx = atan2(-localZ, hypot(localX, localY))` に変更し、斜め方向を正しく分解できるようにした（符号の最終確認はデモ/実機）
- 修正: マネキン生成直後に出し分けが適用されるまでの間、全員にマネキンが見える穴。生成時に `setVisibleByDefault(false)` を設定し、見せる相手だけ `showEntity` する方式に変更。本人に自分のマネキンが見え続ける問題も解消。生成直後は即座に出し分けを適用する
- 修正: `tickCounter` が実行回数ベースで、更新間隔を変えると出し分け周期やデモの波の速さが変わる問題。経過 tick 数で数えるよう変更
- 修正: Floodgate API の参照が一度失敗すると再試行されない問題。未解決の間は 100 tick に1回だけ再試行する
- 修正: `/vivebridge reload` で更新間隔が再適用されない問題。スケジュールを登録し直すよう変更
- 改善: 腰（waist）がない場合の体の向きを頭に即時追従させず、最大約60度/秒で遅れて追従させる（首振りが全身回転になるのを防止）

## v0.3.0 (2026-11-24)

- Phase 3 の表示出し分けを VR モードにも適用（従来はデモモード時のみ）
- 目視確認用に config `show-mannequin-to-java` を追加（デフォルト false）。true にすると Java 版プレイヤーにもマネキンを表示する（Phase 2 の目視確認用）
- 肩位置の基準を「足元+1.38m 固定」から head.pos 基準（頭の約0.32m下）に変更。しゃがみ・seated でも肩と手の相対位置が崩れにくい
- 股関節の基準に waist メタデータを使用（ない場合は従来どおり足元+0.86m）
- `/vivebridge status` に Java 向けマネキン表示の状態を追加
- Stage 2（見た目・関節）の技術調査が完了し、本命ルート（Geyser カスタムエンティティ＋エンティティプロパティ同期）の成立見込みを確認（docs/stage2-research.md）

## v0.2.0 (2026-11-24)

- デモモードを追加（config `demo-mode`、デフォルト false）: VRでないプレイヤーにもマネキンを付け、サイン波の擬似ポーズ（右腕を振る・左腕スイング・足踏み・頭の揺れ）を再生する。VR実機なしで統合版への表示を検証するための機能
- Phase 3 の表示出し分けを先行実装（デモモード時のみ有効）: Floodgate 判定で、統合版プレイヤーには本人の通常モデルを隠してマネキンを見せ、Javaプレイヤーにはマネキンを隠して通常モデルを見せる（hideEntity / showEntity を使用。Floodgate API は反射で参照し、コンパイル依存を持たない）
- `/vivebridge status` の出力にデモモードの状態を追加

## v0.1.1 (2026-11-24)

- 修正: VRモードを解除したプレイヤーのマネキンが残り続ける問題（しるふぁのコードレビュー指摘による発見）
- 防具立てに `setCollidable(false)` を追加し、プレイヤーと衝突しないようにした

## v0.1.0 (2026-11-23)

- 初版リリース
- VSE メタデータ（`head.pos` 等）から VR プレイヤーを検出し、追従する防具立て（マネキン）をスポーン
- 頭・腕・脚ポーズの反映（肩→手、股関節→足先の方向ベクトルから Euler 角へ近似変換。脚は FBT 時）
- マネキンの頭に本人のプレイヤーヘッドを装備。名前タグの末尾に ` (VR)`
- `/vivebridge status` / `/vivebridge reload` コマンド
- デバッグ用ポーズ座標ログ（config `debug-pose-log`、Phase 1 のデータ取得実証用）
