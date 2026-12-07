/**
 * Agent template wire records.
 *
 * <p>Their only consumers are the {@code cp.agent} controllers and the {@code cp.service}
 * template services. Moving them out of the {@code cp.agent} root keeps the principal slice from
 * reaching into the agent slice just to name a request or a view: the records stay one Java
 * package away from both, so the slice graph no longer sees a {@code principal -> agent} edge.</p>
 *
 * <p>Record names and components are unchanged, so the HTTP/JSON wire shape is identical; this is
 * a CP-internal package boundary, not a contract change.</p>
 */
package com.cc01cc.p.xihe.cp.agent.model;
