# VivecraftBedrockBridge

日本語 | [English](README.en.md)

**Vivecraft（Java版VR）のプレイヤーの動きを、統合版（Bedrock）のプレイヤーにも見せる**ための Paper プラグインです。

通常、Vivecraft の頭・腕・脚の動きは Vivecraft 同士でしか見えません。Geyser 経由の統合版プレイヤーには通常のプレイヤーモデルしか表示されません。
本プラグインは、Vivecraft Spigot Extension (VSE) の開発者向けメタデータから VR プレイヤーのポーズを読み取り、追従する防具立て（マネキン）に同じポーズを取らせることで、Geyser 公式パック (GeyserIntegratedPack) の「防具立てカスタムポーズ」対応を通じて統合版へ動きを届けることを目指します。

## サーバー接続情報

- Java版: `mcgraw-pcos.tun.ply.gg`
- 統合版 (Bedrock): `reliablebiscuit.wdn.gg` （ポート 19132）

プロジェクトの背景・調査結果・フェーズ計画は [docs/PROJECT.md](docs/PROJECT.md) を参照してください。

## 動作環境

- Paper サーバー (Minecraft 1.21 以降想定。開発サーバーは 26.3)
- [Vivecraft Spigot Extension](https://modrinth.com/project/o8TGTrsR) (VSE)
- 統合版対応には Geyser + Floodgate + GeyserIntegratedPack

## 仕組み

1. VSE が各 VR プレイヤーの `Player` に付けているメタデータ (`head.pos`, `righthand.pos`, `lefthand.pos`, FBT 時は `waist` / `*foot` など) を読み取る
2. VR プレイヤーの位置に防具立て（マネキン）を追従させる
3. 頭の向き・肩→手の方向・腰→足の方向から各部位のポーズ角度を計算してマネキンに反映する（腕・脚は簡易 IK 近似）
4. 統合版クライアントは GeyserIntegratedPack 経由で防具立てのポーズを受け取り、マネキンが VR プレイヤーと同じように動いて見える

ポーズ精度の注意: 統合版へ送られる角度は Geyser 側で 1 度単位に丸められます（手先換算で約 1cm 刻み）。

## コマンド

- `/vivebridge status` — VR プレイヤーとマネキンの状態表示
- `/vivebridge reload` — config 再読み込み (権限: `vivebridge.admin`、デフォルト OP)

## 設定 (config.yml)

- `update-interval-ticks` — ポーズ更新間隔 (デフォルト 2)
- `debug-pose-log` — ポーズ座標の定期ログ出力 (デフォルト false)
- `mannequin-name-suffix` — マネキンの名前タグ末尾 (デフォルト ` (VR)`)
- `mannequin-hide-when-not-vr` — 非VR (ヘッドセットを外した等) の状態が続いたらマネキンを消す (デフォルト true。false で即時削除)
- `mannequin-hide-delay-ticks` — 非VRが何 tick 続いたらマネキンを消すか (デフォルト 60 = 3秒。一瞬の VR 判定外れで消えないための猶予)

## ビルド

```
./gradlew jar
```

出力: `build/libs/VivecraftBedrockBridge.jar` をサーバーの `plugins/` に入れてください。

## 開発状況

- v0.6.1: v0.6.0 の実地テストで見つかった2件を修正。①手の勝手なねじれ（万歳・手振り時）: 上腕フレームを前フレームからの平行移動＋法線補正（スルーレート制限付き）へ変更し、フレーム間ツイストの最悪値を 176.7° → 13.3° に抑制。②手・腕の肩へのめり込み: 胴体楕円体への押し出しを追加し、侵入した手ターゲット・肘だけを表面へ戻す（通常姿勢は無影響）。数値ハーネス 44 チェック全合格。本番サーバーへデプロイ・起動検証済み（目視確認は次回接続時）
- v0.6.0: Stage 3 の S3-1（肘の2ボーン化）を実装。統合版向けプロパティで上腕（肩→肘）と前腕（肘→手）を分離し、前腕プロパティ（vb_rfore_* / vb_lfore_*）が 0 固定でなくなった。肘位置は FBT 時は VSE の実肘メタデータを優先し、非FBT 時は肩・手・ポールベクトル（肘は斜め後方・外側・下方）からの簡易2ボーンIKで推定。ツイストは屈曲 15° 以上で肘平面の法線が決め、未満では前フレーム維持＋ブレンド率低下、屈曲は 0〜160° に解剖学的クランプ。すね（膝）は S3-2 で後続。本番サーバー（Geyser 2.12.2-b1328）へデプロイ・起動検証済み（肘の曲がりの目視確認は次回接続時）
- v0.5.2: 非VR時にマネキンを消す機能を実装。ヘッドセットを外すと Vivecraft がデスクトップモードへ落ちることを検出に使い、非VR状態が `mannequin-hide-delay-ticks`（デフォルト 60 tick = 3秒）続いたらマネキンを削除する（近接センサーのチャタリングで消えたり出たりしないためのヒステリシス。トグルは `mannequin-hide-when-not-vr`、デフォルト true）。マネキン再生成時は装備ミラーを強制適用し、無装備で戻る事故を防止。本番サーバーへデプロイ・起動検証済み（目視確認は次回接続時、要 `demo-mode: false`）
- v0.5.1 + パック [0,1,4]: 兜が空のときのプレイヤーヘッド被せを config `mannequin-player-head-fallback`（デフォルト false）でゲート化（統合版で頭がスティーブ化する問題への対処）、腕ポーズの swing-twist 分解による手元のねじれ除去、クライアントエンティティ定義への `enable_attachables: true` 追加とジオメトリへの `hat` 骨追加（防具が描画されない問題への仮説）。本番サーバーへデプロイ・起動検証済み（3件とも目視確認は次回接続時）
- パック [0,1,3]: 統合版カスタムエンティティの装備・手持ち描画に対応（ジオメトリへ rightItem / leftItem と、バニラ防具の結合用に rightArm / leftArm / rightLeg / leftLeg のエイリアス骨を追加）。本番サーバーへデプロイ・起動検証済み（実地検証: 手持ちは描画 OK、防具は描画されず → [0,1,4] で対処中）
- v0.5.0: Stage 2 のポーズ連動を実装。プラグインが Geyser API 経由で 29 個のエンティティプロパティ（vb_*）へ毎 tick ポーズ角度を送り、リソースパック [0,1,2] のアニメーションが統合版で骨回転として描画する（前腕・すねは 0 固定で Stage 3 待ち）。装備・手持ちアイテムのマネキンへのミラーリングも追加。本番サーバーへデプロイ・起動検証済み（ポーズ追従は目視確認済み）
- v0.4.0: Stage 2 のプラグイン⇔Geyser 拡張ファイル連携を実装（マネキン UUID を拡張の mannequins.txt へ自動登録）。S2-0（定義差し替え）と S2-1（リソースパック配布＋スキン描画）を alternapc 本番サーバーで実地検証済み
- v0.3.1: ミーナ（Claude）のレビューを受けた修正版（腕ポーズ計算式、マネキン生成時の表示穴、tickCounter、Floodgate再試行、reload間隔反映、体の向きの遅れ追従）
- v0.3.0: Phase 3 の表示出し分けを VR モードにも適用、肩・腰の基準を head.pos / waist に変更、Java 向けマネキン表示トグル (`show-mannequin-to-java`) を追加
- v0.2.0: デモモード (VRなしで統合版表示を検証する擬似ポーズ) + Phase 3 の表示出し分けを先行実装 (デモモード時のみ)
- v0.1.1: VRモード解除時にマネキンが残る問題を修正、当たり判定なしを追加
- v0.1.0: Phase 1 (VSE メタデータからのポーズ取得) + Phase 2 初版 (マネキン追従と頭・腕・脚ポーズ反映)
- 実地テスト (VR 実機でのポーズ確認、統合版での表示確認) はこれから
- 変更点の詳細は [CHANGELOG.md](CHANGELOG.md) を参照

## 検証サーバー

本プラグインの検証用サーバーが稼働中です（検証中のため、予告なく再起動・仕様変更があります）。

- アドレス: `vivecraft-view-for-bedrock.go.tryaltare.ai`
- Java版: アドレスのみで参加できます (Paper / Minecraft 26.3)
- 統合版: アドレス + ポート `25073` (Geyser + Floodgate 対応、Javaアカウントなしでも参加可)
- リージョンはストックホルムのため、日本からは ping が高めです

## 作者

あるキド (Earlgrey-Arukido) + ALTERNA (おるたなっち)
