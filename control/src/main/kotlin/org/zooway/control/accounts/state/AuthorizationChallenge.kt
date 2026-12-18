package org.zooway.control.accounts.state

internal class AuthorizationChallenge(val nonce: String, val verifier: String, val redirect: String, val inviteCode: String)
