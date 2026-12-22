package com.github.ibm.mapepire.requests;

import com.github.ibm.mapepire.ClientRequest;
import com.github.ibm.mapepire.DataStreamProcessor;
import com.github.ibm.mapepire.SystemConnection;
import com.github.ibm.mapepire.SystemConnection.ConnectionMethod;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

public class Reconnect extends ClientRequest {

    public Reconnect(final DataStreamProcessor _io, final SystemConnection _conn, final JsonObject _reqObj) {
        super(_io, _conn, _reqObj);
    }

    @Override
    protected void go() throws Exception {
        final JsonElement props = getRequestField("props");
        final JsonElement connectionType = getRequestField("technique");
        final JsonElement applicationName = getRequestField("application");
        final JsonElement passwordElement = getRequestField("password");
        final JsonElement passElement = null != passwordElement ? passwordElement : getRequestField("pass");
        final JsonElement pwElement = null != passElement ? passElement : getRequestField("pw");

        ConnectionMethod technique = ConnectionMethod.getDefault();
        if (null != connectionType) {
            try {
                technique = ConnectionMethod.valueOf(connectionType.getAsString().toUpperCase());
            } catch (final Exception _e) {
                throw new RuntimeException("Invalid connection technique specified");
            }
        }

        final String jdbcProps = (null != props) ? props.getAsString() : null;
        final String appName = (null != applicationName) ? applicationName.getAsString() : null;
        final char[] password = (null != pwElement && !pwElement.isJsonNull()) ? pwElement.getAsString().toCharArray() : null;

        getSystemConnection().reconnect(technique, jdbcProps, appName, password);
        addReplyData("job", getSystemConnection().getJdbcJobName());
    }

    @Override
    public boolean isForcedSynchronous() {
        return true;
    }

}
