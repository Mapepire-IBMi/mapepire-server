package com.github.ibm.mapepire;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Tests how reply values are written as JSON. None of these tests connect to an IBM i. */
public class DataStreamProcessorSendResponseTest {

    private static String send(final Object _data) throws IOException {
        final StringWriter out = new StringWriter();
        new DataStreamProcessor(new ByteArrayInputStream(new byte[0]), new PrintWriter(out), null, true).sendResponse(Collections.singletonMap("data", _data));
        return out.toString();
    }

    @Test
    public void writesDecimalsInPlainNotation() throws IOException {
        final List<BigDecimal> row = Arrays.asList(new BigDecimal("0E-9"), new BigDecimal("0E-7"), new BigDecimal("1.00E-7"), new BigDecimal("-1E-63"), new BigDecimal("180.000000000"), null);
        assertEquals("{\"data\":[0.000000000,0.0000000,0.000000100,-0." + String.join("", Collections.nCopies(62, "0")) + "1,180.000000000,null]}\n", send(row));
    }

    @Test
    public void keepsExponentOutsideDecimalRange() throws IOException {
        assertEquals("{\"data\":[1E+6144,1E-6143]}\n", send(Arrays.asList(new BigDecimal("1E+6144"), new BigDecimal("1E-6143"))));
    }
}
