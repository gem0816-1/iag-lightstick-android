# IAG 云端管理后台

后台用 Python、SQLite、React 和 Ant Design。一个管理员登录后，在左栏管理云端编排，在右栏管理 App 版本。手机从公开入口读取已启用且公开的编排和更新清单。

## 本地运行

以下命令在 Linux 或 WSL 的 `backend/` 目录执行。需要 Python 3.11+、Node.js 22 LTS（22.13+）和 OpenSSL。

```
npm --prefix preset-admin-web ci
npm --prefix preset-admin-web run build
python3 -B server.py --db data/iag.sqlite3 init
python3 -B server.py --db data/iag.sqlite3 create-user --open-id publisher
openssl req -x509 -newkey rsa:2048 -nodes -days 7 -subj "/CN=localhost" \
  -addext "subjectAltName=IP:127.0.0.1" -keyout data/dev-key.pem -out data/dev-cert.pem
python3 -B arrangement_admin.py --db data/iag.sqlite3 --frontend preset-admin-web/dist \
  --port 18082 --origin https://127.0.0.1:18082 --publisher-open-id publisher \
  --tls-cert data/dev-cert.pem --tls-key data/dev-key.pem
```

创建账号时在终端输入自己的登录密钥。用生成的本地证书访问后台，在「云端编排」选择编排器导出的 `.iagcue.json`，保存后可点「公开到 App」。 [打开本地后台](https://127.0.0.1:18082/iag-admin/)

## 启用版本管理

在 Linux 下准备一个服务器可写的 APK 目录，例如 `data/updates/`。准备与目标架构匹配的 Android SDK Build Tools 和 Java 21 运行时。`--release-tools` 指向包含 `jre/bin/java`、`apksigner.jar`、`aapt2` 及相应 Linux 运行库的目录。

用 `apksigner verify --print-certs` 查看你自己的已签名直装 APK 的证书 SHA-256。将工具目录和证书 SHA-256 填入下列环境变量，然后运行带版本管理的后台。

```
mkdir -p data/updates
python3 -B arrangement_admin.py --db data/iag.sqlite3 --frontend preset-admin-web/dist \
  --port 18082 --origin https://127.0.0.1:18082 --publisher-open-id publisher \
  --tls-cert data/dev-cert.pem --tls-key data/dev-key.pem \
  --public-files data/updates --release-tools "$IAG_APK_TOOLS" \
  --release-signer-sha256 "$IAG_SIGNER_SHA256"
```

上传 `com.iag.lightstick` 的签名直装 APK，最大 128 MiB。后端校验签名和版本后切换 `latest.json`。右栏保留历史 APK，备注单独保存在 `version-notes.json`。正式部署使用运营者自己的 HTTPS、数据库和签名配置。

## 验证

```
python3 -B -m unittest discover -v
npm --prefix preset-admin-web run lint
npm --prefix preset-admin-web run build
```
