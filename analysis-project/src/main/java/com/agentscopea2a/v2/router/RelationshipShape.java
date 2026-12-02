package com.agentscopea2a.v2.router;

/** 维度关系形态 A–E（Doc 2 §7.1）+ UNCERTAIN。 */
public enum RelationshipShape {
    A_SINGLE_DIMENSION,
    B_CROSS_LEVEL,
    C_MULTI_PEER,
    D_DRILL_DOWN,
    E_MULTI_DRILL_DOWN,
    UNCERTAIN
}
