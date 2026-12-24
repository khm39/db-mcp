package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.Cancellation;

/** One call. session is the ID of the conversation, or null if no hook reported it. */
public record Caller(String tool, String session, Approver approver, Cancellation cancellation) {}
