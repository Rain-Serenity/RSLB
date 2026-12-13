package com.rserene.chosen.server.login;

import net.minecraft.util.crypto.SessionKeys;
import net.minecraft.util.crypto.StreamCryptoUtils;

/**
 * 单个登录连接在握手期间的会话状态。
 *
 * 记录客户端上报的用户名、来源 IP，以及在 ServerboundKeyPacket 阶段依据
 * 26.4 的 X25519 会话密钥交换（SessionKeyExchange）计算出的会话密钥与
 * IV 种子。后两者在客户端回传 ServerboundOptionsAppliedPacket 后被用于
 * 为连接启用 AES 加密，并在此之前完成 hasJoined 校验。
 */
public class LoginSession {
    private final String username;
    private final String ip;

    /** hasJoined 校验通过后待启用的会话密钥（null 表示尚未就绪）。 */
    private volatile SessionKeys sessionKeys;

    /** 由会话密钥完整性摘要派生出的双向 IV（null 表示尚未就绪）。 */
    private volatile StreamCryptoUtils.IVPair ivPair;

    /** 用于 hasJoined 的服务端会话标识（26.4 起为 HMAC 派生的 Base32 摘要）。 */
    private volatile String serverId;

    public LoginSession(String username, String ip) {
        this.username = username;
        this.ip = ip;
    }

    public String getUsername() {
        return username;
    }

    public String getIp() {
        return ip;
    }

    public SessionKeys getSessionKeys() {
        return this.sessionKeys;
    }

    public void setSessionKeys(SessionKeys sessionKeys) {
        this.sessionKeys = sessionKeys;
    }

    public StreamCryptoUtils.IVPair getIvPair() {
        return this.ivPair;
    }

    public void setIvPair(StreamCryptoUtils.IVPair ivPair) {
        this.ivPair = ivPair;
    }

    public String getServerId() {
        return this.serverId;
    }

    public void setServerId(String serverId) {
        this.serverId = serverId;
    }

    /** 清理握手密钥，避免明文密钥在内存中留存过久。 */
    public void clearKeys() {
        this.sessionKeys = null;
        this.ivPair = null;
    }
}
