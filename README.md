# RTMU-WebCTC_1.21.1

WebCTC の 1.21.1 移植バージョン。**NeoForge / Fabric 両対応**。

このmodは Claude Code、Codex を使用して制作しています。

## 導入

[RTMU 本体](https://github.com/325-Sunnygo/RealTrainModUnofficial) **1.1.0 以降**が必要です。
使っているローダーに合う `.jar` を、本体と同じ `mods` フォルダへ入れてください。

- NeoForge: `RTMU-WebCTC_1.21.1-neoforge-x.x.x.jar`
- Fabric: `RTMU-WebCTC_1.21.1-fabric-x.x.x.jar` ([Fabric API](https://modrinth.com/mod/fabric-api) も必要)

## 使い方

ワールドかサーバーを起動すると、ブラウザで <http://localhost:8080/> を開けます。
ポートと、表示する URL は `config/webctc.cfg` で変えられます。

地図と在線は誰でも見られます。次のページと操作には**ログイン**が必要です。

- アカウント、レールグループ、ウェイポイント、連動盤 (TeCon)
- 列車、信号、連動盤の操作

### ログイン

1. ゲーム内で `/webctc auth` を実行します。
2. チャットに出た URL をクリックします (1 回だけ、10 分以内に使えます)。

ログインは 6 時間有効です。サーバーを止めるとログアウトされます。

アカウントページで **Passkey** を登録すると、次からはコマンドなしでログインできます。
Passkey はブラウザの仕様で、`https` か `localhost` で開いたときだけ使えます。

## ビルド

[RTMU 本体のリポジトリ](https://github.com/325-Sunnygo/RealTrainModUnofficial)のサブプロジェクト (`webctc`) としてビルドします。

## Credits

All original design and code © the WebCTC authors (**Kaiz_JP**, **masa0300**).
This port preserves the original **AGPL-3.0** license and author attribution.

1.21.1 への移植: 325-Sunnygo
