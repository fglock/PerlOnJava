package org.perlonjava.frontend.astnode;

/** One ordered catch arm in a try statement. A null filter matches any exception. */
public final class TryCatchClause {
    public final Node catchParameter;
    /** Complete predicate, evaluated after binding {@link #catchParameter}; null means catch-all. */
    public final Node filterExpression;
    public final Node catchBlock;
    public final int tokenIndex;

    public TryCatchClause(Node catchParameter, Node filterExpression, Node catchBlock, int tokenIndex) {
        this.catchParameter = catchParameter;
        this.filterExpression = filterExpression;
        this.catchBlock = catchBlock;
        this.tokenIndex = tokenIndex;
    }
}
