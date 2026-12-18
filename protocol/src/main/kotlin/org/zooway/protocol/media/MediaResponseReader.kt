package org.zooway.protocol.media

import org.zooway.common.delegation.MediaReply
import org.zooway.protocol.transport.ProviderResponseReader
import org.springframework.web.reactive.function.client.ClientResponse
import tools.jackson.databind.ObjectMapper

internal class MediaResponseReader(mapper: ObjectMapper, maxBytes: Int) : ProviderResponseReader<MediaReply>(mapper, maxBytes, ::MediaReply) {
    internal fun reply(response: ClientResponse, poll: MediaTaskFields?, asyncCreate: Boolean, credential: String? = null) =
        if (poll == null) providerJson(response, credential, asyncCreate)
        else providerJson(response, credential, asyncCreate, poll.failedTask)
}
