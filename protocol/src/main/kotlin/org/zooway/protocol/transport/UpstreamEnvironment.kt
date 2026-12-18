package org.zooway.protocol.transport

import org.zooway.common.credentials.CredentialKeyring

/** Catalog references may select upstream credentials, never the local encryption root. */
internal fun upstreamEnvironment(name: String): String? =
    if (CredentialKeyring.isReservedReference(name)) null else System.getenv(name)
