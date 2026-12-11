package com.example;

/**
 * Fixture de subclase: permite comprobar `subtypes_in_project` sobre Base
 * y `supertypes_in_project` sobre Derived (I-SPN-03).
 */
public class Derived extends Base {

    @Override
    public int getValue() {
        return super.getValue() + 1;
    }

    public String label() {
        return "derived";
    }
}
