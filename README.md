# GutitubowConnect

Paper 26.3 向けの **Gutitubow × `lovespaces/ranker` 連携プラグイン** です。  
Gutitubow プラグインが出力するチャットログやスコアボードを読み取り、`lovespaces/ranker` と同一の PostgreSQL データベースへの保存・ランク計算・Discord 指定チャンネルへの結果送信・Discord ランクロール自動付与・**オンオフ切り替え可能な Discord チャンネル用スコアボード機能**（Discord スラッシュコマンド対応）を提供します。

## 主な機能

1. **`lovespaces/ranker` 完全準拠のランクシステム**
   - 同じ PostgreSQL スキーマ（`users` / `ranks` テーブル）をそのまま共有
   - ポイント計算式:
     - `kills * 5 + hits`
     - 総合ランキング 1 位をキル（`killed_first`）: `+15`
     - 試合最下位（`is_last`）: `-5`
     - 試合前総合 1 位かつ今回 2 位以下（`was_first`）: `-3`
     - 試合前が四皇ランク（`was_king`）: `-15`
     - 下限 `0` ポイント
   - ランク昇格・降格判定および最上位「四皇」の 4 人上限（`IsFourth`）に対応
2. **Discord Bot（JDA）での試合結果送信 & ロール自動同期**
   - 指定チャンネルへ試合サマリーおよび各プレイヤーの詳細 Embed（試合結果・ポイント増減 `diff`・ランク変動）を自動送信
   - ランク昇格・降格時に Discord サーバー上のランクロールを自動で付与／解除
3. **オンオフ切り替え可能な Discord チャンネル用スコアボード**
   - 指定した Discord チャンネルに総合ランキング（スコアボード）Embed を送信し、試合結果保存時・定期更新時に同じメッセージを自動編集して最新化
   - Discord の `/scoreboard on|off|toggle|channel|refresh|status` または Minecraft の `/gbconnect sb on|off|toggle|refresh|status` からいつでも ON / OFF や送信先チャンネルを切り替え可能（状態は `discord-scoreboard.yml` に永続化）
4. **Gutitubow プラグイン出力の自動読み取り**
   - Log4j2 コンソールログ監視（カラーコード除去済みの正規表現マッチ）
   - Bukkit メインスコアボードの Objective 読み取り
   - 補助計測（Paper の弓ヒット・死亡イベントによる `killed_first`・ヒット数・キル数・順位補完）

## 導入手順

1. `build/libs/GutitubowConnect-1.0.0.jar` を Paper 26.3 サーバーの `plugins/` フォルダに配置して起動します。
2. 生成された `plugins/GutitubowConnect/config.yml` を編集します。
   - `database.url`: `lovespaces/ranker` の `.env` にある `DATABASE_URL` をそのまま貼り付け可能
   - `discord.bot-token`: Discord Bot のトークン（権限: `Send Messages`, `Embed Links`, `Manage Roles`、`applications.commands` スコープが必要。Bot ロールはランクロールより上位に配置してください）
   - `discord.guild-id`: Discord サーバー ID（スラッシュコマンドを即時反映するため設定推奨）
   - `discord.result-channel-id`: 試合結果を送信するチャンネル ID
   - `discord.scoreboard.channel-id`: スコアボードを送信するチャンネル ID（Discord の `/scoreboard channel` でも設定可能）
   - `discord.admin-role-id`: `/scoreboard` 操作を許可する管理者ロール ID（空なら「サーバー管理」権限で判定）
3. `/gbconnect reload` を実行し、`/gbconnect status` で DB・Discord がともに `接続済み` になっていることを確認します。

## Discord スラッシュコマンド一覧

| コマンド | 権限 | 説明 |
| --- | --- | --- |
| `/scoreboard on` | 管理者 | Discord チャンネル用スコアボードの送信・自動更新を ON にする |
| `/scoreboard off` | 管理者 | Discord チャンネル用スコアボードの自動更新を OFF にする |
| `/scoreboard toggle` | 管理者 | スコアボードの ON / OFF を切り替える |
| `/scoreboard refresh` | 管理者 | 今すぐ最新データでスコアボードを更新する |
| `/scoreboard channel <#channel>` | 管理者 | スコアボードの送信先テキストチャンネルを設定・変更する |
| `/scoreboard status` | 管理者 | 現在の ON/OFF 状態・送信先チャンネル・メッセージリンクを表示 |
| `/gbtop` | 全員 | 現在の総合ランキング（スコアボード）を自分だけに表示 |
| `/gbrank [user] [mcid]` | 全員 | 指定プレイヤーのランク・ポイント・総合順位・次ランク進捗を表示 |

## Minecraft コマンド一覧 (`/gbconnect`, エイリアス `/gbc`)

| コマンド | 権限 | 説明 |
| --- | --- | --- |
| `/gbconnect sb <on\|off\|toggle\|refresh\|status>` | OP | Discord スコアボードの ON/OFF 切替・更新・状態確認 |
| `/gbconnect status` | OP | DB・Discord・スコアボード・計測状態を表示 |
| `/gbconnect reload` | OP | `config.yml` を再読み込みし DB/Discord に再接続 |
| `/gbconnect debug [on\|off]` | OP | Gutitubow ログ読み取りのデバッグ出力を ON/OFF |
| `/gbconnect dump-sb` | OP | メインスコアボードの全 Objective とスコア一覧を表示 |
| `/gbconnect record <mcid> <順位> <ヒット> <キル> [killedFirst] [isLast]` | OP | 1 名分の試合結果を手動で DB 保存・Discord 送信（動作テスト用） |
| `/gbconnect finish` | OP | 現在計測中の試合結果を手動で確定・送信 |

## ビルド方法

JDK 25 環境で以下を実行します:

```powershell
.\gradlew.bat build
```

成果物: `build/libs/GutitubowConnect-1.0.0.jar`
