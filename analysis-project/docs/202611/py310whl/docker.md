方案：官方静态包离线安装

为什么不用 .deb/apt 离线包：20.10.x 的 deb 只有 focal/jammy（Ubuntu 20/22）仓库有，Ubuntu 24.04 没有官方包，硬装会跟 containerd/runc
依赖冲突；如果目标是麒麟内网机更装不上。静态包自带 dockerd + containerd + runc + docker-init + docker-proxy，只依赖内核（overlay2 模块），任何 glibc Linux 2.17+ 都能跑，之前麒麟
Gauss 套件那台机器也适用。

1. 联网机下载（Windows 或 docker-host 都行）

curl -O https://download.docker.com/linux/static/stable/x86_64/docker-20.10.24.tgz
# 可选：compose v2（20.10 时代用独立 binary）
curl -LO https://github.com/docker/compose/releases/download/v2.5.1/docker-compose-linux-x86_64

2. 内网机安装

tar -xzf docker-20.10.24.tgz
cp docker/* /usr/bin/
cp docker-compose-linux-x86_64 /usr/bin/docker-compose && chmod +x /usr/bin/docker-compose
groupadd -f docker
usermod -aG docker $USER   # 可选，免 sudo

3. systemd 单元（静态包不自带，手写）

/etc/systemd/system/docker.service：

[Unit]
Description=Docker Application Container Engine
After=network.target

[Service]
ExecStart=/usr/bin/dockerd
Restart=always
RestartSec=5
LimitNOFILE=1048576
Delegate=yes
KillMode=process

[Install]
WantedBy=multi-user.target

systemctl daemon-reload && systemctl enable --now docker
docker version   # Client 和 Server 都应显示 20.10.24

4. 内网机的两个坑

- 没有 registry：镜像全部用 docker load -i xxx.tar 导入（联网机 docker save 导出）。或者内网起一个 registry:2 容器做私有仓库。
- daemon.json 提前放好 /etc/docker/daemon.json（data-root 指大盘目录、日志上限），首次启动前写入，避免后面迁 data-root。
- 确认内核有 overlay：lsmod | grep overlay，没有就 modprobe overlay（写进 /etc/modules-load.d/）。