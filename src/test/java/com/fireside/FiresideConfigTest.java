package com.fireside;

import static org.junit.Assert.assertFalse;

import org.junit.Test;

public class FiresideConfigTest
{
	private final FiresideConfig defaults = new FiresideConfig()
	{
	};

	@Test
	public void iconUploadIsOptIn()
	{
		assertFalse(defaults.uploadIcons());
	}

	@Test
	public void nothingIsSentByDefault()
	{
		assertFalse(defaults.sendingEnabled());
	}
}
