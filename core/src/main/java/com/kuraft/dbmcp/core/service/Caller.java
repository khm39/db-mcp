package com.kuraft.dbmcp.core.service;

import com.kuraft.dbmcp.core.Cancellation;

/** 1回の呼び出し。session は会話の番号で、フックの知らせがなければ null。 */
public record Caller(String tool, String session, Approver approver, Cancellation cancellation) {}
