# basic.smartedu.cn 网页版接口笔记

以下接口与请求格式基于 2026-12-25 对 `basic.smartedu.cn/syncClassroom` 页面和官方登录页公开接口的整理。页面实例：

```text
https://basic.smartedu.cn/syncClassroom?defaultTag=<学段id>/<年级id>/<学科id>/<版本id>/<册次id>/<新旧教材id>
```

示例里的 `defaultTag` 解码后是：小学 / 一年级 / 语文 / 统编版 / 上册 / 新教材。

## 1. 公开课程目录

| 用途 | 方法 | URL |
|---|---|---|
| 学段/年级/学科/版本/册次/新旧教材标签树 | GET | `https://s-file-1.ykt.cbern.com.cn/zxx/ndrs/tags/national_lesson_tag.json` |
| 教材索引版本和分片列表 | GET | `https://s-file-1.ykt.cbern.com.cn/zxx/ndrs/national_lesson/teachingmaterials/version/data_version.json` |
| 教材列表分片 | GET | `data_version.urls[]` 返回的 `part_100..103.json` |
| 教材详情 | GET | `https://s-file-2.ykt.cbern.com.cn/zxx/ndrs/national_lesson/teachingmaterials/details/{materialId}.json` |
| 教材章节目录树（一级/二级目录） | GET | `https://s-file-1.ykt.cbern.com.cn/zxx/ndrv2/national_lesson/trees/{materialId}.json` |
| 教材课程资源列表 | GET | `https://s-file-1.ykt.cbern.com.cn/zxx/ndrs/national_lesson/teachingmaterials/{materialId}/resources/parts.json`，再取返回的 `part_*.json` |

标签 JSON 的 `hierarchies` 里混着 `{"hierarchy_name":"年级","children":[...]}` 这类分组包装；真正的标签有 `tag_id` / `tag_name`。选中某个标签后，它的子级在 `hierarchies` 里。

每条教材记录的 `tag_list` 包含它的全部标签 id。对 `defaultTag` 的六个 id 取交集即可定位教材：

```text
小学 / 一年级 / 语文 / 统编版 / 上册 / 新教材
→ materialId = b7062df1-f929-458e-964c-d778f89ca255
→ 62 个 national_lesson 课程包
```

课程列表每个条目是一个课程包（`resource_type_code = national_lesson`），包含 `id`（`activityId`）、`title`、`chapter_ids` / `chapter_paths`、`custom_properties.ext_properties.lesson_list`。打开原版课程卡片的 URL 形态：

章节树 JSON 是数组，每个一级节点有 `id` / `title` / `child_nodes`，`child_nodes` 是二级节点（通常就是课时）。本项目实测的教材均为两层：例如数学苏教版一年级上册有 9 个一级节点、28 个二级课时。`allLessons[].chapter_ids` 的最后一项与二级节点 `id` 对应，界面按这个关系做“一级目录 → 二级课程”的展开/折叠显示，并按树顺序排列。

```text
https://basic.smartedu.cn/syncClassroom/classActivity
  ?activityId=<id>
  &chapterId=<chapter_paths[0] 的最后一段>
  &teachingmaterialId=<materialId>
  &fromPrepare=0
  &classHourId=lesson_1
```

## 2. 登录

网页“登录”最终跳到：

```text
https://auth.smartedu.cn/uias/login
```

这是官方登录页。切换二维码登录的 DOM 开关是 `.flx_v_codebox`；登录页使用 `Xuser` SDK 轮询扫码状态，扫码确认后 `getTicket()`，再提交 `/uias/ticketForm`，随后带着 SSO Cookie 跳回主站。

本项目在 `LoginActivity` 中直接加载这个官方页面，并用：

```js
document.querySelector('.flx_v_codebox').click()
```

切换到手机扫码。页面一旦从 `auth.smartedu.cn` 跳回 `*.smartedu.cn` 主站，就认为登录完成并返回 App。

登录完成后 CookieManager 中会有 HttpOnly Cookie，名字形如：

```text
UC_SSO_TGC-e5649925-441d-4a53-b525-51a2f1c4e0a8-product
```

## 3. 用 SSO Cookie 换 UC Token

网页版的 Xuser SDK 用 SSO Cookie 获取 `access_token` 和 `mac_key`：

```http
GET https://sso.basic.smartedu.cn/v1.1/sso/tokens
Referer: https://basic.smartedu.cn/
SDP-APP-ID: e5649925-441d-4a53-b525-51a2f1c4e0a8
Cookie: <CookieManager 中 sso.basic.smartedu.cn 的 Cookie>
```

返回 JSON 里包含：

```json
{"access_token":"…","mac_key":"…","expires_at":"2027-01-01T…"}
```

`MediaGateway.fetchToken()` 负责这一步；缺 `SDP-APP-ID` 时实测会返回 403。

### X-ND-AUTH 签名

后续媒体请求需要：

```text
nonce     = 当前毫秒时间戳 + ":" + 8 位大写字母/数字随机串
relative  = URL 的 rawPath + ("?" + rawQuery，若有)
host      = URL 的 host（有非默认端口则加 :port）
toSign    = nonce + "\n" + METHOD + "\n" + relative + "\n" + host + "\n"
mac       = Base64(HMAC-SHA256(key=mac_key, data=toSign))
header    = MAC id="<access_token>",nonce="<nonce>",mac="<mac>"
```

请求头名为 `X-ND-AUTH`。已用实际请求验证签名算法完全一致：`relative` 必须包含查询串（如 `?accessToken=...`）。

## 4. 取播放地址

课程资源详情（`activityId` 即课程包的 `id`）：

```http
GET https://s-file-2.ykt.cbern.com.cn/zxx/ndrv2/national_lesson/resources/details/{activityId}.json
```

`relations.national_course_resource[]` 里找 `resource_type_code == "micro_lesson_video"`。它的 `ti_items[]` 中 `ti_format == "m3u8"` 的条目的 `ti_storages` 是不同清晰度的 m3u8 地址（含 1920x1080、1280x720、852x480、640x360；本项目取 1920x1080 优先）。

播放列表请求需要同时带：

1. 在 m3u8 URL 后追加 `?accessToken=<access_token>`（已有 `?` 则用 `&`）；
2. 顶部加 `X-ND-AUTH` 签名（签名要包含加上 accessToken 后的完整 path+query）。

## 5. HLS 密钥与解密

m3u8 内含：

```text
#EXT-X-KEY:METHOD=AES-128,URI="https://ndvideo-key.ykt.eduyun.cn/v1/resource_keys/<keyId>",IV=0x000...000
```

密钥不是直接下载的，要按网页播放器的 `keyCallback` 走两步：

```http
GET https://ndvideo-key.ykt.eduyun.cn/v1/resource_keys/<keyId>/signs
→ {"nonce":"<时间戳>:<随机串>"}

sign = MD5(nonce + keyId).hexString.substring(0, 16)

GET https://ndvideo-key.ykt.eduyun.cn/v1/resource_keys/<keyId>?nonce=<URL编码后的 nonce>&sign=<sign>
→ {"id":"<keyId>","key":"<Base64 的 AES-ECB 密文>"}
```

后续两步都要带 `X-ND-AUTH`。取到 `key` 后：

- AES-128-ECB + PKCS5/PKCS7 解密 `Base64Decode(key)`；
- 解密口令 = `sign` 的 16 个 ASCII 字节；
- 明文为 16 个字符（形如 `ace266393cf444f3`）；
- 这 16 个 ASCII 字节就是 TS 分片的 AES-128-CBC key；IV 用 m3u8 的 `IV=0x...`（没有则用 media sequence 的 16 字节大端）。

`.ts` 分片 URL 也需要带 `X-ND-AUTH`（签名针对分片 URL 本身）；实测带签名即可 200，无需 accessToken 查询串。

## 6. Android 6 的落地方式

MiTV3S 的系统 WebView 56 在解析网页版新版 JS 时报 `Uncaught SyntaxError: Unexpected token ...`，因此不能直接用官方 WebView 播放。`HlsProxyServer` 的实现：

1. 在 `127.0.0.1:<随机端口>` 起一个只监听本机的 HTTP Server；
2. 把已取到的 m3u8 改写成本地分片 URL，并去掉 `EXT-X-KEY`；
3. `VideoView` 请求本地分片时，代理带 `X-ND-AUTH` 取上游 `.ts`，用上面的 key/IV 做 AES-CBC 解密，把明文 MPEG-TS 返回给 `VideoView`；
4. `VideoView` 播放本地明文 m3u8，不需要 root，也不要求系统 WebView 支持现代 JS。

本项目不会把 token、Cookie 或登录密码写入源码、日志或打包资源。
