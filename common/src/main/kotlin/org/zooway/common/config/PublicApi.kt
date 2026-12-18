package org.zooway.common.config

const val MODEL_API_PREFIX = "/gateway"
const val PORTAL_API_PREFIX = "/portal/v1/api"
const val ADMIN_NAMESPACE = "/admin"
const val ADMIN_API_PREFIX = "/admin/v1/api"

fun isPublicPageApi(path: String) = path == ADMIN_NAMESPACE || path.startsWith("$ADMIN_NAMESPACE/") ||
    path == PORTAL_API_PREFIX || path.startsWith("$PORTAL_API_PREFIX/")
