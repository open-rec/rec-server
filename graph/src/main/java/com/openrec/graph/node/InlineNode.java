package com.openrec.graph.node;

/**
 * Opts a constant-time, request-local node into execution on the graph caller. Implementations must never block,
 * perform I/O, or depend on the input size. Deadlines still guard publication, but inline work cannot be interrupted
 * independently.
 */
public interface InlineNode extends Node {}
