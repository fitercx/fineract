package com.crediblex.fineract.portfolio.loc.commands;

import com.crediblex.fineract.portfolio.loc.collection.SharedCollectionAccountWriteService;
import lombok.RequiredArgsConstructor;
import org.apache.fineract.commands.annotation.CommandType;
import org.apache.fineract.commands.handler.NewCommandSourceHandler;
import org.apache.fineract.infrastructure.core.api.JsonCommand;
import org.apache.fineract.infrastructure.core.data.CommandProcessingResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@CommandType(entity = "LINE_OF_CREDIT", action = "OPENCOLLECTIONACCOUNT")
public class LineOfCreditOpenCollectionAccountCommandHandler implements NewCommandSourceHandler {

    private final SharedCollectionAccountWriteService writeService;

    @Override
    @Transactional
    public CommandProcessingResult processCommand(final JsonCommand command) {
        return this.writeService.open(command.entityId(), command);
    }
}
