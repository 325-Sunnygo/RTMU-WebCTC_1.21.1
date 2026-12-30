# RTMU-WebCTC_1.21.1

[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-62b47a)](https://www.minecraft.net/)
[![RTMUnofficial](https://img.shields.io/badge/RTMUnofficial-1.1.0%EF%BD%9E-ffb6ca)](https://github.com/325-Sunnygo/RealTrainModUnofficial)
[![NeoForge](https://img.shields.io/badge/NeoForge-21.1%EF%BD%9E-e07a2e)](https://neoforged.net/)
[![Fabric](https://img.shields.io/badge/Fabric-0.16.14%EF%BD%9E-c6a97a)](https://fabricmc.net/)
[![Release](https://img.shields.io/github/v/release/325-Sunnygo/RTMU-WebCTC_1.21.1?label=Release&color=2ea44f)](https://github.com/325-Sunnygo/RTMU-WebCTC_1.21.1/releases/latest)

## 概要 / About

ブラウザから列車や信号の状態を確認し、操作できるmodです。<br>
WebCTCの1.21.1移植版で、RealTrainModUnofficialの追加modです。<br>
<br>
Lets you monitor and control trains and signals from your browser.<br>
This is a port of WebCTC to 1.21.1 and an add-on for RealTrainModUnofficial.<br>
<br>
このmodは Claude Code、Codex を使用して制作しています。<br>
This mod was made using Claude Code and Codex.

## 注意事項 / Notice

導入や更新の前に、**必ずワールドデータのバックアップを取ってください**。<br>
このmodの使用によって生じた損害や損失について、作者は一切責任を負いません。<br>
<br>
**Make sure to back up your world data** before installing or updating this mod.<br>
The author is not responsible for any damage or loss caused by using this mod.

## ダウンロード / Download

- [最新リリース / Latest Release](https://github.com/325-Sunnygo/RTMU-WebCTC_1.21.1/releases/latest)
- [RTMU本体 / RealTrainModUnofficial](https://github.com/325-Sunnygo/RealTrainModUnofficial/releases/latest) (必須 / Required)

## 機能 / Features

### ● 路線図

線路、信号、列車の位置を地図に表示します<br>
Shows tracks, signals and train positions on a map.

### ● ウェイポイント

駅などの名前を地図に登録します<br>
Registers names such as stations on the map.

ゲーム内では `/webctc waypoint create <ID> <表示名>` と `/webctc waypoint delete <ID>` で操作できます。

### ● レールグループ

線路をまとめて、信号をまとめて扱います<br>
Groups rails so that their signals can be handled together.

`/railgroup setsignal <uuid> <0～7>` で信号を設定できます。

### ● 連動盤 (TeCon)

ブラウザ上に連動盤を作って操作します<br>
Create and operate an interlocking panel in your browser.

## 使い方 / How to use

ワールドかサーバーを起動すると、ブラウザで <http://localhost:8080/> を開けます。<br>
Start a world or server, then open <http://localhost:8080/> in your browser.

地図と在線は誰でも見られます。ほかのページと操作には **ログイン** が必要です。<br>
Anyone can view the map and train positions. The other pages and all controls require **logging in**.

1. ゲーム内で `/webctc auth` を実行します / Run `/webctc auth` in the game
2. チャットに出たURLをクリックします (1回だけ、10分以内) / Click the URL shown in chat (once, within 10 minutes)

ログインは6時間有効で、サーバーを止めるとログアウトされます。<br>
A login lasts 6 hours and ends when the server stops.

アカウントページで **Passkey** を登録すると、次からはコマンドなしでログインできます。Passkeyは `https` か `localhost` で開いたときだけ使えます。<br>
Register a **Passkey** on the account page to log in without the command next time. Passkeys only work over `https` or on `localhost`.

### 設定 / Config

`config/webctc.cfg` で変更します。

- `port number` : WebCTCが使うポート / Port used by WebCTC (`8080`)
- `access url` : ゲーム内で表示するURL / URL shown in the game
- `access port` : 表示するポート。0なら `port number` と同じ / Port shown in the URL. 0 means the same as `port number`

## 導入方法 / How to install

[RTMU本体](https://github.com/325-Sunnygo/RealTrainModUnofficial) **1.1.0以降**を導入した状態で、使うローダーに合う `.jar` を同じ `mods` フォルダに入れます。<br>
Install [RealTrainModUnofficial](https://github.com/325-Sunnygo/RealTrainModUnofficial) **1.1.0 or later** first, then put the `.jar` for your loader into the same `mods` folder.

- NeoForge : `RTMU-WebCTC_1.21.1-neoforge-x.x.x.jar`
- Fabric : `RTMU-WebCTC_1.21.1-fabric-x.x.x.jar` ※1

※1:[Fabric API](https://modrinth.com/mod/fabric-api) も必要です。<br>
[Fabric API](https://modrinth.com/mod/fabric-api) is also required.

## 開発 / Development

[RTMU本体のリポジトリ](https://github.com/325-Sunnygo/RealTrainModUnofficial)の直下に、`webctc` という名前で置いてビルドします。Java 21が必要です。<br>
Clone this repository into the [RealTrainModUnofficial repository](https://github.com/325-Sunnygo/RealTrainModUnofficial) as `webctc` and build it there. Java 21 is required.

```sh
git clone https://github.com/325-Sunnygo/RealTrainModUnofficial.git
cd RealTrainModUnofficial
git clone https://github.com/325-Sunnygo/RTMU-WebCTC_1.21.1.git webctc
./gradlew :webctc:assemble                 # NeoForge
(cd fabric && ./gradlew :webctc:assemble)  # Fabric
```

## クレジット / Credits

- WebCTC : Kaiz_JP, masa0300
- 1.21.1への移植 / Port to 1.21.1 : [325-Sunnygo](https://github.com/325-Sunnygo)

## License

原作のライセンスと著作者表示を引き継いでいます。<br>
This port keeps the original **AGPL-3.0** license and author attribution. See [LICENSE](LICENSE) for details.
