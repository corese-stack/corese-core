package fr.inria.corese.core.next.query.impl.sparql.bridge;

import fr.inria.corese.core.next.data.api.literal.XSDDatatype;
import fr.inria.corese.core.next.data.api.literal.RDFDatatype;
import fr.inria.corese.core.next.data.api.model.DatatypeValue;
import fr.inria.corese.core.next.data.api.term.Literal;
import fr.inria.corese.core.next.query.api.exception.QueryTypeErrorException;

import javax.xml.datatype.DatatypeConstants;

/** Implements SPARQL relational comparison without RDF ordering tie-breakers. */
final class NativeValueComparison {

    private NativeValueComparison() {
    }

    /**
     * Evaluates value equality, retaining errors for unsupported literal pairs.
     *
     * @param left left operand
     * @param right right operand
     * @return whether the operands are equal
     * @throws QueryTypeErrorException if literal values cannot be compared
     */
    static boolean valueEquals(DatatypeValue left, DatatypeValue right) {
        if (left.sameTerm(right)) {
            return true;
        }
        if (!(left instanceof Literal first) || !(right instanceof Literal second)) {
            return false;
        }
        if (first.isNumber() && second.isNumber()) {
            return first.equalsWE(second);
        }
        if (first.getCoreDatatype() == RDFDatatype.LANGSTRING
                || second.getCoreDatatype() == RDFDatatype.LANGSTRING) {
            return false;
        }
        if (isText(first) && isText(second)) {
            return first.sameTerm(second);
        }
        if (first.getCoreDatatype() == XSDDatatype.BOOLEAN
                && second.getCoreDatatype() == XSDDatatype.BOOLEAN) {
            return first.booleanValue() == second.booleanValue();
        }
        if (isComparableCalendar(first, second)) {
            return compareLiterals(first, second) == 0;
        }
        // Two calendar-type literals with different XSD types (e.g., xsd:date vs xsd:dateTime)
        // are observably different RDF terms — different datatype IRIs imply they cannot be equal.
        if (isCalendarType(first) && isCalendarType(second)) {
            return false;
        }
        throw new QueryTypeErrorException("RDF literal values are not equality-comparable");
    }

    /**
     * Identifies plain and language-tagged strings for RDF term equality.
     *
     * @param literal operand to classify
     * @return whether the operand is a string
     */
    private static boolean isText(Literal literal) {
        return literal.getCoreDatatype() == XSDDatatype.STRING
                || literal.getCoreDatatype() == RDFDatatype.LANGSTRING;
    }

    static int compare(DatatypeValue left, DatatypeValue right) {
        if (left.isNumber() && right.isNumber()
                && left instanceof Literal leftLiteral
                && right instanceof Literal rightLiteral) {
            return compareNumbers(leftLiteral, rightLiteral);
        }
        if (left instanceof Literal leftLiteral && right instanceof Literal rightLiteral) {
            return compareLiterals(leftLiteral, rightLiteral);
        }
        throw incomparable();
    }

    private static int compareNumbers(Literal left, Literal right) {
        if (isFloatingPoint(left) || isFloatingPoint(right)) {
            return compareFloatingPoint(left.doubleValue(), right.doubleValue());
        }
        return left.decimalValue().compareTo(right.decimalValue());
    }

    private static int compareLiterals(Literal left, Literal right) {
        if (left.getCoreDatatype() == XSDDatatype.STRING
                && right.getCoreDatatype() == XSDDatatype.STRING) {
            return left.getLabel().compareTo(right.getLabel());
        }
        if (isComparableCalendar(left, right)) {
            // Fast path: when both dateTime labels are in UTC (ending with "Z") or both have no
            // timezone, the ISO 8601 canonical form is lexicographically ordered — skip the
            // costly XMLGregorianCalendar.compare() normalization.
            if (left.getCoreDatatype() == XSDDatatype.DATETIME) {
                String ll = left.getLabel();
                String rl = right.getLabel();
                boolean leftZ = ll.endsWith("Z");
                boolean rightZ = rl.endsWith("Z");
                char llOffset = ll.length() >= 19 ? ll.charAt(ll.length() - 6) : 0;
                char rlOffset = rl.length() >= 19 ? rl.charAt(rl.length() - 6) : 0;
                boolean leftNoTz = !leftZ && ll.length() >= 19 && llOffset != '+' && llOffset != '-';
                boolean rightNoTz = !rightZ && rl.length() >= 19 && rlOffset != '+' && rlOffset != '-';
                if ((leftZ && rightZ) || (leftNoTz && rightNoTz)) {
                    return ll.compareTo(rl);
                }
            }
            int comparison = left.calendarValue().compare(right.calendarValue());
            if (comparison != DatatypeConstants.INDETERMINATE) {
                return comparison;
            }
        }
        throw incomparable();
    }

    private static int compareFloatingPoint(double left, double right) {
        if (Double.isNaN(left) || Double.isNaN(right)) {
            throw new QueryTypeErrorException("NaN is not order-comparable");
        }
        if (left < right) {
            return -1;
        }
        return left > right ? 1 : 0;
    }

    private static boolean isFloatingPoint(Literal literal) {
        return literal.getCoreDatatype() == XSDDatatype.FLOAT
                || literal.getCoreDatatype() == XSDDatatype.DOUBLE;
    }

    private static boolean isComparableCalendar(Literal left, Literal right) {
        if (left.getCoreDatatype() != right.getCoreDatatype()) {
            return false;
        }
        return left.getCoreDatatype() instanceof XSDDatatype datatype && switch (datatype) {
            case DATE, DATETIME, TIME -> true;
            default -> false;
        };
    }

    private static boolean isCalendarType(Literal literal) {
        return literal.getCoreDatatype() instanceof XSDDatatype datatype && switch (datatype) {
            case DATE, DATETIME, TIME -> true;
            default -> false;
        };
    }

    private static QueryTypeErrorException incomparable() {
        return new QueryTypeErrorException(
                "RDF values are not order-comparable in a SPARQL expression");
    }
}
