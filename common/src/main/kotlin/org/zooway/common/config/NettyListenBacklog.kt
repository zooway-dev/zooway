package org.zooway.common.config

import io.netty.channel.ChannelOption
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.reactor.netty.NettyReactiveWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer

class NettyListenBacklog(
    @param:Value("\${zooway.http.listen-backlog:\${ZOOWAY_HTTP_LISTEN_BACKLOG:8192}}") private val backlog: Int,
) : WebServerFactoryCustomizer<NettyReactiveWebServerFactory> {
    override fun customize(factory: NettyReactiveWebServerFactory) {
        require(backlog > 0) { "HTTP listen backlog must be positive" }
        factory.addServerCustomizers({ server -> server.option(ChannelOption.SO_BACKLOG, backlog) })
    }
}
